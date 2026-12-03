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
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Read-only GitHub intake. Each poll drives at most one durable conversation event per repository.
 */
final class GithubIssueControl {
    private static final Pattern PIN = Pattern.compile("Issue-body-sha256: ([a-f0-9]{64})");
    private static final String FOLLOW = "pi-bridge: continue\n";
    private final GithubApi api;
    private final IssueControlConfig.Repository config;
    private final TaskCoordinator coordinator;
    private final PrintStream diagnostics;

    GithubIssueControl(GithubApi api, IssueControlConfig.Repository config, TaskCoordinator coordinator, PrintStream diagnostics) {
        this.api = api;
        this.config = config;
        this.coordinator = coordinator;
        this.diagnostics = diagnostics;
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
            run(scope, issue, previous, false);
            return true;
        }
        if (task != null && (previous == null || task.state() != State.DONE || task.prNumber() != null || task.sessionPath() == null)) {
            return false;
        }
        var thread = api.get(scope.issue(issue));
        if (!isOpenIssue(thread, issue)) {
            return false;
        }
        var comments = api.pages(scope.issue(issue) + "/comments?per_page=100", alias("/issues/" + issue + "/comments"));
        var candidates = new ArrayList<Comment>();
        for (var item : comments) {
            var candidate = comment(scope, issue, item, previous != null);
            if (candidate != null && newer(candidate, previous)) {
                candidates.add(candidate);
            }
        }
        candidates.sort(Comparator.comparing(Comment::created).thenComparingLong(Comment::id));
        for (var candidate : candidates) {
            var previousOptions = previous == null ? null : previous.options();
            IssueAssignment event;
            try {
                event = approve(scope, issue, thread, candidate, previousOptions);
            } catch (IllegalArgumentException e) {
                String slug = config.coordinator().repository();
                diagnostics.printf("pi-bridge: %s#%d comment %d: %s%n", slug, issue, candidate.id(), e.getMessage());
                continue;
            }
            if (event != null) {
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
            case PENDING, PREPARING, READY, FOLLOW_UP, STARTING, RUNNING, INTERRUPTED -> true;
            default -> false;
        };
    }

    private void run(Scope scope,
            int issue,
            IssueAssignment event,
            boolean confirm) throws IOException, InterruptedException, SQLException, RpcFailure {
        coordinator.runIssue(issue, event, () -> verify(scope, issue, event), confirm);
    }

    private void verify(Scope scope, int issue, IssueAssignment recorded) throws IOException, InterruptedException {
        TaskCoordinator.verifyGithubRepository(api, config.coordinator());
        if (id(api.get("/user").path("id")) != scope.observer()) {
            throw new IOException("GitHub observer changed during issue authorization");
        }
        var thread = api.get(scope.issue(issue));
        if (!isOpenIssue(thread, issue)) {
            throw new IOException("Issue is no longer open and eligible");
        }
        var comment = comment(scope, issue, api.get(scope.comment(recorded.comment())), recorded.followUp());
        IssueAssignment fresh;
        try {
            var previous = recorded.followUp() ? recorded.options() : null;
            fresh = comment == null ? null : approve(scope, issue, thread, comment, previous);
        } catch (IllegalArgumentException e) {
            throw new IOException("Approved issue options no longer match local policy", e);
        }
        if (fresh == null || !fresh.proof().equals(recorded.proof()) || !fresh.options().equals(recorded.options())) {
            throw new IOException("Issue revision or approval changed before execution");
        }
    }

    private record Comment(long id, long author, Instant created, Instant updated, String body) {
    }

    private @Nullable Comment comment(Scope scope, int issue, JsonNode node, boolean followUp) throws IOException {
        var user = node.path("user");
        if (!authorized(scope, user)) {
            return null;
        }
        String body = node.path("body").stringValue("");
        boolean relevant = followUp ? body.replace("\r\n", "\n").startsWith(FOLLOW) : PIN.matcher(body.strip()).matches();
        if (!relevant) {
            return null;
        }
        String issueUrl = node.path("issue_url").stringValue("");
        if (!issueUrl.equalsIgnoreCase("https://api.github.com" + scope.issue(issue))) {
            throw new IOException("Assignment comment does not belong to this issue");
        }
        var created = timestamp(node, "created_at");
        var updated = timestamp(node, "updated_at");
        if (updated.isBefore(created)) {
            throw new IOException("Invalid issue comment revision");
        }
        return created.isAfter(scope.since()) ? new Comment(id(node.path("id")), id(user.path("id")), created, updated, body) : null;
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
        JsonNode approved = null;
        for (var candidate : api.pages(endpoint, alias)) {
            var actor = candidate.path("user");
            if ("+1".equals(candidate
                    .path("content")
                    .stringValue(null)) && authorized(scope, actor) && timestamp(candidate, "created_at").isAfter(comment.updated())) {
                if (approved == null || id(candidate.path("id")) < id(approved.path("id"))) {
                    approved = candidate;
                }
            }
        }
        if (approved == null) {
            return null;
        }
        String raw;
        if (previous != null) {
            raw = comment.body().replace("\r\n", "\n").substring(FOLLOW.length());
        } else {
            raw = thread.path("body").stringValue("");
            if (!comment.body().strip().equals("Issue-body-sha256: " + sha256(raw))) {
                throw new IllegalArgumentException("Issue body changed; pin its current SHA-256 and obtain a fresh approval");
            }
        }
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
                .toString(), comment.updated().toString(), sha256(comment.body()), sha256(raw), id(approved.path("id")), id(approved
                .path("user")
                .path("id")), timestamp(approved, "created_at").toString()));
        return new IssueAssignment(comment.id(), comment.created(), proof, parsed.prompt(), options, previous != null, false);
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
