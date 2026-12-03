package dev.praml.pibridge;

import dev.praml.pibridge.TaskStore.State;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * GitHub intake using snapshot-bound approval comments. No code or branch publication.
 */
final class GithubIssueControl {
    private static final String REQUEST = "Approve this issue revision with 👍 here. After editing the issue, use the new approval comment.";
    private static final String FOLLOW = "pi-bridge: continue\n";
    private final GithubApi api;
    private final IssueControlConfig.Repository config;
    private final TaskCoordinator coordinator;
    private final PrintStream diagnostics;
    private final QuotaGate quotaGate;
    private boolean requestPublished;

    @FunctionalInterface
    interface QuotaGate {
        boolean cooling(String account) throws SQLException;
    }

    GithubIssueControl(GithubApi api,
            IssueControlConfig.Repository config,
            TaskCoordinator coordinator,
            PrintStream diagnostics,
            QuotaGate quotaGate) {
        this.api = api;
        this.config = config;
        this.coordinator = coordinator;
        this.diagnostics = diagnostics;
        this.quotaGate = quotaGate;
    }

    private record Scope(String repo, long observer, Instant since) {
        String issue(int number) {
            return repo + "/issues/" + number;
        }

        String comment(long id) {
            return repo + "/issues/comments/" + id;
        }
    }

    private Scope scope() throws IOException, InterruptedException, SQLException {
        String repo = TaskCoordinator.verifyGithubRepository(api, config.coordinator());
        long observer = id(api.get("/user").path("id"));
        var since = coordinator.store().activateIssues(observer, api.serverTime(repo));
        return new Scope(repo, observer, since);
    }

    void poll() throws IOException, InterruptedException, SQLException, RpcFailure {
        requestPublished = false;
        Scope scope = scope();
        var issues = api.pages(scope.repo() + "/issues?state=open&per_page=100", alias("/issues"));
        var numbers = new java.util.TreeSet<Integer>();
        for (var item : issues) {
            if (!item.has("pull_request")) {
                long number = id(item.path("number"));
                if (number > Integer.MAX_VALUE) {
                    throw new IOException("GitHub issue number exceeds supported range");
                }
                numbers.add((int) number);
            }
        }
        for (int issue : numbers) {
            if (tick(scope, issue)) {
                return;
            }
        }
    }

    void recover(int issue, boolean confirmedStopped) throws IOException, InterruptedException, SQLException, RpcFailure {
        var scope = scope();
        var task = coordinator.store().find(config.coordinator().repository(), issue).orElseThrow(() -> new IOException("No such task"));
        if (!pending(task.state())) {
            throw new IOException("Task has no unsettled GitHub event");
        }
        var event = coordinator.store().latestIssueEvent(task.id()).orElseThrow(() -> new IOException("Task has no recorded GitHub event"));
        run(scope, issue, event, confirmedStopped);
    }

    private boolean tick(Scope scope, int issue) throws IOException, InterruptedException, SQLException, RpcFailure {
        var task = coordinator.store().find(config.coordinator().repository(), issue).orElse(null);
        var previous = task == null ? null : coordinator.store().latestIssueEvent(task.id()).orElse(null);
        if (task != null && previous != null && pending(task.state())) {
            var state = task.state();
            if (state == State.WAITING_QUOTA && config.quota() == null) {
                return false; // Opt-out never resumes a stored checkpoint.
            }
            if (cooling(previous)) {
                return false;
            }
            if (state == State.WAITING_QUOTA) {
                try {
                    run(scope, issue, previous, false);
                } catch (IOException e) {
                    var current = coordinator.store().get(task.id()).orElseThrow();
                    if (current.state() != State.WAITING_QUOTA) {
                        throw e; // Never hide uncertainty after launch.
                    }
                    diagnostics.printf("pi-bridge: quota continuation for issue #%d deferred: %s%n", issue, e.getMessage());
                    return false;
                }
                return true;
            }
            boolean stopped = List.of(State.PENDING, State.READY, State.INTERRUPTED, State.FOLLOW_UP).contains(state);
            if (!previous.fenced() && stopped) {
                var thread = api.get(scope.issue(issue));
                if (!isOpenIssue(thread, issue)) {
                    return false;
                }
                var refreshed = previous.followUp() ? currentFollowUp(scope, issue, thread, previous) : initial(scope, issue, thread);
                if (refreshed == null) {
                    return requestPublished;
                }
                if (cooling(refreshed)) {
                    return false;
                }
                verify(scope, issue, refreshed);
                if (!previous.equals(refreshed)) {
                    coordinator.store().replaceUnfencedIssue(task, previous, refreshed);
                }
                run(scope, issue, refreshed, false);
            } else {
                run(scope, issue, previous, false);
            }
            return true;
        }
        if (task != null && (previous == null || task.state() != State.DONE || task.prNumber() != null || task.sessionPath() == null)) {
            return false;
        }
        var thread = api.get(scope.issue(issue));
        if (!isOpenIssue(thread, issue)) {
            return false;
        }
        if (previous == null) {
            var event = initial(scope, issue, thread);
            if (event != null && !cooling(event)) {
                verify(scope, issue, event);
                if (coordinator.stage(issue, event)) {
                    run(scope, issue, event, false);
                    return true;
                }
            }
            return requestPublished;
        }
        var comments = comments(scope, issue);
        var candidates = new ArrayList<Comment>();
        for (var item : comments) {
            var candidate = followUp(scope, issue, item);
            if (candidate != null && newer(candidate, previous)) {
                candidates.add(candidate);
            }
        }
        candidates.sort(Comparator.comparing(Comment::created).thenComparingLong(Comment::id));
        for (var candidate : candidates) {
            var previousOptions = previous.options();
            IssueAssignment event;
            try {
                event = approve(scope, issue, thread, candidate, previousOptions);
            } catch (IllegalArgumentException e) {
                String slug = config.coordinator().repository();
                diagnostics.printf("pi-bridge: %s#%d comment %d: %s%n", slug, issue, candidate.id(), e.getMessage());
                continue;
            }
            if (event != null && !cooling(event)) {
                verify(scope, issue, event);
                if (coordinator.stage(issue, event)) {
                    run(scope, issue, event, false);
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean pending(State state) {
        return switch (state) {
            case PENDING, PREPARING, READY, FOLLOW_UP, STARTING, RUNNING, INTERRUPTED, WAITING_QUOTA -> true;
            default -> false;
        };
    }

    private List<JsonNode> comments(Scope scope, int issue) throws IOException, InterruptedException {
        return api.pages(scope.issue(issue) + "/comments?per_page=100", alias("/issues/" + issue + "/comments"));
    }

    private @Nullable IssueAssignment initial(Scope scope,
            int issue,
            JsonNode thread) throws IOException, InterruptedException, SQLException {
        String digest = revision(thread);
        var store = coordinator.store();
        var request = store.approvalRequest(issue);
        if (request == null || !request.digest().equals(digest)) {
            boolean trustedAuthor = authorized(scope, thread.path("user"));
            boolean eligible = request != null || (trustedAuthor && timestamp(thread, "created_at").isAfter(scope.since()));
            if (!eligible) {
                // Older issues and issues from other authors require an authorized nomination.
                String suffix = "/issues/" + issue + "/reactions";
                String endpoint = scope.issue(issue) + "/reactions?content=%2B1&per_page=100";
                eligible = reaction(scope, endpoint, alias(suffix), scope.since()) != null;
            }
            if (thread.path("body").stringValue("").isBlank()) {
                if (request != null) {
                    store.clearApprovalRequest(issue);
                }
                return null;
            }
            if (!eligible || requestPublished) {
                return null;
            }
            verifyScope(scope);
            request = store.requestApproval(issue, digest); // Fence the non-idempotent POST before sending it.
            requestPublished = true;
            var payload = PiRpc.JSON.createObjectNode().put("body", requestBody(request));
            var posted = api.post(scope.issue(issue) + "/comments", payload);
            var comment = approvalComment(scope, issue, request, posted);
            if (comment == null) {
                throw new IOException("GitHub did not confirm the approval comment");
            }
            store.confirmApprovalRequest(issue, request, comment.id());
            return null;
        }
        var comment = requestComment(scope, issue, request);
        if (comment == null) {
            return null;
        }
        try {
            return approve(scope, issue, thread, comment, null);
        } catch (IllegalArgumentException e) {
            diagnostics.printf("pi-bridge: issue #%d: %s%n", issue, e.getMessage());
            return null;
        }
    }

    private @Nullable Comment requestComment(Scope scope,
            int issue,
            TaskStore.ApprovalRequest request) throws IOException, InterruptedException, SQLException {
        Long comment = request.comment();
        if (comment != null) {
            var fetched = approvalComment(scope, issue, request, api.get(scope.comment(comment)));
            return fetched != null && fetched.id() == comment ? fetched : null;
        }
        // A lost POST response is reconciled by the unique bridge-authored marker, never by repeating POST.
        Comment found = null;
        for (var item : comments(scope, issue)) {
            var candidate = approvalComment(scope, issue, request, item);
            if (candidate != null) {
                if (found != null) {
                    throw new IOException("More than one comment matches the unconfirmed approval request");
                }
                found = candidate;
            }
        }
        if (found != null) {
            coordinator.store().confirmApprovalRequest(issue, request, found.id());
        }
        return found;
    }

    private static String requestBody(TaskStore.ApprovalRequest request) {
        return REQUEST + "\n\n<!-- pi-bridge-approval:" + request.nonce() + " -->";
    }

    private static @Nullable Comment approvalComment(Scope scope,
            int issue,
            TaskStore.ApprovalRequest request,
            JsonNode node) throws IOException {
        var user = node.path("user").path("id");
        boolean observer = user.isIntegralNumber() && user.canConvertToLong() && user.longValue() == scope.observer();
        if (!observer || !requestBody(request).equals(node.path("body").stringValue(""))) {
            return null;
        }
        var data = checkedComment(scope, issue, node, scope.observer());
        return data.created().isBefore(scope.since()) ? null : data;
    }

    private void run(Scope scope,
            int issue,
            IssueAssignment event,
            boolean confirm) throws IOException, InterruptedException, SQLException, RpcFailure {
        if (!cooling(event)) {
            coordinator.runIssue(issue, event, () -> verify(scope, issue, event), confirm, config.quota());
        }
    }

    private boolean cooling(IssueAssignment event) throws SQLException {
        var policy = config.quota();
        return policy != null && policy.supports(event.options().profile()) && quotaGate.cooling(policy.account());
    }

    private void verify(Scope scope, int issue, IssueAssignment recorded) throws IOException, InterruptedException {
        verifyScope(scope);
        var thread = api.get(scope.issue(issue));
        if (!isOpenIssue(thread, issue)) {
            throw new IOException("Issue is no longer open and eligible");
        }
        IssueAssignment fresh;
        try {
            fresh = recorded.followUp() ? currentFollowUp(scope, issue, thread, recorded) : verifyInitial(scope, issue, thread, recorded);
        } catch (IllegalArgumentException e) {
            throw new IOException("Approved issue options no longer match local policy", e);
        }
        if (fresh == null || !fresh.proof().equals(recorded.proof()) || !fresh.options().equals(recorded.options())) {
            throw new IOException("Issue revision or approval changed before execution");
        }
    }

    private void verifyScope(Scope scope) throws IOException, InterruptedException {
        TaskCoordinator.verifyGithubRepository(api, config.coordinator());
        if (id(api.get("/user").path("id")) != scope.observer()) {
            throw new IOException("GitHub observer changed during issue authorization");
        }
    }

    private @Nullable IssueAssignment verifyInitial(Scope scope,
            int issue,
            JsonNode thread,
            IssueAssignment event) throws IOException, InterruptedException {
        TaskStore.ApprovalRequest request;
        try {
            request = coordinator.store().approvalRequest(issue);
        } catch (SQLException e) {
            throw new IOException("Could not read the recorded approval request", e);
        }
        if (request == null || !java.util.Objects.equals(request.comment(), event.comment()) || !request
                .digest()
                .equals(revision(thread))) {
            return null;
        }
        var comment = approvalComment(scope, issue, request, api.get(scope.comment(event.comment())));
        return comment == null ? null : approve(scope, issue, thread, comment, null);
    }

    private @Nullable IssueAssignment currentFollowUp(Scope scope,
            int issue,
            JsonNode thread,
            IssueAssignment event) throws IOException, InterruptedException {
        var comment = followUp(scope, issue, api.get(scope.comment(event.comment())));
        return comment == null ? null : approve(scope, issue, thread, comment, event.options());
    }

    private record Comment(long id, long author, Instant created, Instant updated, String body) {
    }

    private @Nullable Comment followUp(Scope scope, int issue, JsonNode node) throws IOException {
        var user = node.path("user");
        if (!authorized(scope, user) || !node.path("body").stringValue("").replace("\r\n", "\n").startsWith(FOLLOW)) {
            return null;
        }
        var data = checkedComment(scope, issue, node, id(user.path("id")));
        return data.created().isAfter(scope.since()) ? data : null;
    }

    private static Comment checkedComment(Scope scope, int issue, JsonNode node, long author) throws IOException {
        String issueUrl = node.path("issue_url").stringValue("");
        if (!issueUrl.equalsIgnoreCase("https://api.github.com" + scope.issue(issue))) {
            throw new IOException("Assignment comment does not belong to this issue");
        }
        var created = timestamp(node, "created_at");
        var updated = timestamp(node, "updated_at");
        if (updated.isBefore(created)) {
            throw new IOException("Invalid issue comment revision");
        }
        return new Comment(id(node.path("id")), author, created, updated, node.path("body").stringValue(""));
    }

    private boolean authorized(Scope scope, JsonNode actor) {
        var id = actor.path("id");
        return "User".equals(actor
                .path("type")
                .stringValue(null)) && id.isIntegralNumber() && id.canConvertToLong() && id.longValue() != scope.observer() && config
                .users()
                .contains(id.longValue());
    }

    private static boolean newer(Comment candidate, @Nullable IssueAssignment last) {
        if (last == null) {
            return true;
        }
        int order = candidate.created().compareTo(last.created());
        return order > 0 || (order == 0 && candidate.id() > last.comment());
    }

    private @Nullable IssueAssignment approve(Scope scope,
            int issue,
            JsonNode thread,
            Comment comment,
            IssueAssignment.@Nullable Options previous) throws IOException, InterruptedException {
        String endpoint = scope.comment(comment.id()) + "/reactions?content=%2B1&per_page=100";
        String alias = alias("/issues/comments/" + comment.id() + "/reactions");
        var approved = reaction(scope, endpoint, alias, comment.updated());
        if (approved == null) {
            return null;
        }
        String text = comment.body().replace("\r\n", "\n");
        String raw = previous == null ? thread.path("body").stringValue("") : text.substring(FOLLOW.length());
        if (raw.getBytes(StandardCharsets.UTF_8).length > PiBridge.PROMPT_LIMIT) {
            throw new IllegalArgumentException("Issue instructions exceed the UTF-8 prompt limit");
        }
        var parsed = IssueOptions.parse(raw);
        if (parsed.prompt().isBlank()) {
            throw new IllegalArgumentException("Issue instructions are empty after removing options");
        }
        var options = config.select(parsed, previous);
        var proof = PiRpc.JSON.writeValueAsString(List.of(id(thread.path("id")), issue, comment.id(), comment.author(), comment
                .created()
                .toString(), comment
                .updated()
                .toString(), sha256(comment.body()), previous == null ? revision(thread) : sha256(raw), id(approved.path("id")), id(approved
                .path("user")
                .path("id")), timestamp(approved, "created_at").toString()));
        return new IssueAssignment(comment.id(), comment.created(), proof, parsed.prompt(), options, previous != null, false);
    }

    private @Nullable JsonNode reaction(Scope scope,
            String endpoint,
            String alias,
            Instant after) throws IOException, InterruptedException {
        JsonNode approved = null;
        for (var candidate : api.pages(endpoint, alias)) {
            var actor = candidate.path("user");
            if ("+1".equals(candidate
                    .path("content")
                    .stringValue(null)) && authorized(scope, actor) && timestamp(candidate, "created_at").isAfter(after)) {
                if (approved == null || id(candidate.path("id")) < id(approved.path("id"))) {
                    approved = candidate;
                }
            }
        }
        return approved;
    }

    private static String revision(JsonNode thread) throws IOException {
        long issueId = id(thread.path("id"));
        var title = thread.path("title");
        var body = thread.path("body");
        if (!title.isString() || !(body.isString() || body.isNull())) {
            throw new IOException("Missing GitHub issue revision fields");
        }
        return sha256(PiRpc.JSON.writeValueAsString(List.of(issueId, title.stringValue(), body.stringValue(""))));
    }

    private String alias(String suffix) {
        return "/repositories/" + config.coordinator().repositoryId() + suffix;
    }

    private static boolean isOpenIssue(JsonNode issue, int number) throws IOException {
        return id(issue.path("number")) == number && !issue.has("pull_request") && "open".equals(issue.path("state").stringValue(null));
    }

    private static long id(JsonNode node) throws IOException {
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= 0) {
            throw new IOException("GitHub identity is missing or invalid");
        }
        return node.longValue();
    }

    private static Instant timestamp(JsonNode node, String key) throws IOException {
        try {
            var instant = Instant.parse(node.path(key).stringValue(""));
            if (!instant.equals(instant.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))) {
                throw new IOException("Unexpected GitHub timestamp resolution");
            }
            return instant;
        } catch (DateTimeParseException e) {
            throw new IOException("Invalid GitHub timestamp");
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
