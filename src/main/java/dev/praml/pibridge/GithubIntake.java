package dev.praml.pibridge;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.GithubStore.Approval;
import static dev.praml.pibridge.GithubStore.Approved;
import static dev.praml.pibridge.GithubStore.Kind;
import static dev.praml.pibridge.GithubStore.Revision;
import static dev.praml.pibridge.GithubStore.Source;

/**
 * All scope and authorization decisions use API data; no policy is delegated to the model.
 */
final class GithubIntake {
    private static final String PAGE = "?per_page=100";
    private static final String GITHUB = "https://api.github.com";
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+");
    private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*");
    private static final int CANDIDATE_LIMIT = 500;
    private static final Duration SCAN_LIMIT = Duration.ofSeconds(30);
    private static final Duration STATUS_LIMIT = Duration.ofSeconds(10);

    record Repository(String section, String configured, GithubConfig.Section policy, long id, String path) {
    }

    private record Team(String path, Map<Long, String> members) {
    }

    private record Authorization(long observer, Set<Long> users, Set<Long> excluded, List<Team> teams, Map<Long, Boolean> checked) {
    }

    private record Scan(Map<Source, Revision> revisions, Map<Source, Approved> approvals) {
    }

    private final GithubConfig config;
    private final GithubApi api;
    private final GithubStore store;
    private final Clock clock;

    GithubIntake(GithubConfig config, GithubApi api, GithubStore store, Clock clock) {
        this.config = config;
        this.api = api;
        this.store = store;
        this.clock = clock;
    }

    List<Repository> resolve() throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        return api.within(SCAN_LIMIT, this::resolveCatalog);
    }

    private List<Repository> resolveCatalog() throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var result = new ArrayList<Repository>();
        var ids = new HashSet<Long>();
        var bindings = new HashMap<String, Long>();
        for (var section : config.sections().entrySet()) {
            for (String slug : section.getValue().repositories()) {
                var info = api.get("/repos/" + slug);
                long id = id(info, "id");
                String canonical = text(info, "full_name");
                if (!ids.add(id) || !REPOSITORY.matcher(canonical).matches() || canonical.endsWith("/.") || canonical.endsWith("/..")) {
                    throw new IOException("duplicate repository ID or invalid repository response");
                }
                bindings.put("repository:" + slug, id);
                bindings.put("repository:" + canonical.toLowerCase(Locale.ROOT), id);
                result.add(new Repository(section.getKey(), slug, section.getValue(), id, "/repos/" + canonical));
            }
        }
        api.checkBudget();
        store.bind(bindings);
        return result;
    }

    void poll(Repository repo) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var scan = api.within(SCAN_LIMIT, () -> observe(repo));
        if (scan != null) {
            api.within(STATUS_LIMIT, () -> {
                publishStatus(repo, scan);
                return null;
            });
        }
    }

    private @Nullable Scan observe(Repository repo) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var baseline = store.baseline(repo.id);
        var auth = authorization(repo);
        if (baseline == null) {
            // No historical scan or task on first successful poll. HTTP Date uses GitHub's clock.
            var time = api.serverTime(repo.path);
            verifyObserver(auth);
            verifyRepository(repo);
            api.checkBudget();
            store.initialize(repo.id, time);
            return null;
        }
        var scan = scan(repo, auth, baseline, 0, false);
        verifyObserver(auth);
        verifyRepository(repo);
        api.checkBudget();
        store.observe(repo.id, 0, scan.approvals, clock.instant(), repo.policy.debounce());
        return scan;
    }

    private void publishStatus(Repository repo, Scan scan) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        for (var reaction : store.reactions(repo.id, scan.revisions)) {
            try {
                String endpoint = "/repositories/" + repo.id + reaction.revision().source().path() + "/reactions";
                api.react(endpoint, reaction.content());
                store.reacted(repo.id, reaction);
            } catch (GithubApi.ApiException e) {
                if (e.rateLimited()) {
                    throw e; // Apply GitHub's backoff instead of immediately sending more requests.
                }
                if (e.statusCode() != 404) {
                    return; // A status grant failure must not block other repositories. Leave it pending.
                }
            } catch (IOException e) {
                return; // Best effort, including timeouts. Never swallow interruption.
            }
        }
    }

    GithubStore.@Nullable Batch refresh(Repository repo,
            int thread) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        return refresh(repo, thread, null);
    }

    GithubStore.@Nullable Batch refresh(Repository repo,
            int thread,
            @Nullable Instant since) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        return api.within(SCAN_LIMIT, () -> refreshThread(repo, thread, since));
    }

    private GithubStore.@Nullable Batch refreshThread(Repository repo,
            int thread,
            @Nullable Instant since) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var baseline = store.baseline(repo.id);
        if (baseline == null) {
            return null;
        }
        var auth = authorization(repo);
        var scan = scan(repo, auth, baseline, thread, true);
        verifyObserver(auth);
        verifyRepository(repo);
        api.checkBudget();
        var now = clock.instant();
        store.observe(repo.id, thread, scan.approvals, now, repo.policy.debounce());
        var batch = store.ready(repo.id, thread, now, since);
        api.checkBudget();
        if (batch != null && batch.prompt().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PiBridge.PROMPT_LIMIT) {
            throw new IOException("GitHub batch exceeds the prompt limit");
        }
        return batch;
    }

    boolean revalidate(Repository repo,
            int thread,
            java.util.UUID task,
            String digest) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        return api.within(SCAN_LIMIT, () -> {
            var evidence = store.consumed(task, repo.id, thread);
            var baseline = store.baseline(repo.id);
            if (baseline == null || evidence.isEmpty() || !digest.equals(GithubStore.Batch
                    .of(repo.id, thread, evidence.stream().map(Approved::revision).toList())
                    .digest())) {
                return false;
            }
            var auth = authorization(repo);
            var issue = api.get(repo.path + "/issues/" + thread);
            if (integer(issue, "number") != thread || !"open".equals(text(issue, "state"))) {
                return false;
            }
            for (var entry : evidence) {
                var original = entry.revision();
                var latest = api.get(repo.path + original.source().path());
                if (!sameRevision(repo, thread, auth, original, latest) || !entry
                        .approval()
                        .equals(approval(repo, auth, baseline, original, latest))) {
                    return false;
                }
            }
            // Re-read after the approval calls, just as on initial dispatch.
            for (var entry : evidence) {
                var original = entry.revision();
                if (!sameRevision(repo, thread, auth, original, api.get(repo.path + original.source().path()))) {
                    return false;
                }
            }
            var latestIssue = api.get(repo.path + "/issues/" + thread);
            boolean sameThread = integer(latestIssue, "number") == thread && isPull(latestIssue) == isPull(issue);
            if (!sameThread || !"open".equals(text(latestIssue, "state"))) {
                return false;
            }
            verifyObserver(auth);
            verifyRepository(repo);
            return true;
        });
    }

    private boolean sameRevision(Repository repo, int thread, Authorization auth, Revision original, JsonNode latest) throws IOException {
        var source = original.source();
        boolean sameSource = id(latest, "id") == source.id() && thread(repo, source.kind(), latest) == thread;
        return sameSource && original.equals(revision(source, thread, auth, latest));
    }

    private void verifyRepository(Repository repo) throws IOException, InterruptedException {
        var current = api.get(repo.path);
        if (id(current, "id") != repo.id || !repo.path.equals("/repos/" + text(current, "full_name"))) {
            throw new IOException("GitHub repository changed during observation");
        }
    }

    private Authorization authorization(Repository repo) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var bindings = new HashMap<String, Long>();
        long observer = observer();
        bindings.put("observer:github.com", observer);
        var users = users(repo.policy.users(), bindings, true);
        var excluded = users(config.excludedUsers(), bindings, false);
        excluded.add(observer);
        var teams = new ArrayList<Team>();
        for (String qualified : repo.policy.teams()) {
            String org = qualified.substring(0, qualified.indexOf('/'));
            String slug = qualified.substring(org.length() + 1);
            var team = api.get("/orgs/" + org + "/teams/" + slug);
            long teamId = id(team, "id");
            var organization = team.path("organization");
            long orgId = id(organization, "id");
            if (!org.equalsIgnoreCase(text(organization, "login")) || !slug.equalsIgnoreCase(text(team, "slug"))) {
                throw new IOException("unexpected GitHub team identity");
            }
            bindings.put("team:" + qualified, teamId);
            bindings.put("organization:" + org, orgId);
            String path = "/organizations/" + orgId + "/team/" + teamId;
            var members = new HashMap<Long, String>();
            for (var member : api.pages(path + "/members" + PAGE, "/teams/" + teamId + "/members")) {
                if (human(member)) {
                    long memberId = id(member, "id");
                    if (members.putIfAbsent(memberId, login(member)) != null) {
                        throw new IOException("duplicate GitHub team member during pagination");
                    }
                }
            }
            teams.add(new Team(path, members));
        }
        store.bind(bindings);
        return new Authorization(observer, users, excluded, teams, new HashMap<>());
    }

    private long observer() throws IOException, InterruptedException {
        var account = api.get("/user");
        if (!human(account)) {
            throw new IOException("gh login is not a GitHub user account");
        }
        return id(account, "id");
    }

    private void verifyObserver(Authorization auth) throws IOException, InterruptedException {
        if (observer() != auth.observer) {
            throw new IOException("host gh login changed during observation");
        }
    }

    private Set<Long> users(Set<String> names, Map<String, Long> bindings, boolean mustBeHuman) throws IOException, InterruptedException {
        var ids = new HashSet<Long>();
        for (String name : names) {
            if (!mustBeHuman && name.endsWith("[bot]")) {
                continue; // Bot actor types are already excluded independently of configuration.
            }
            var user = api.get("/users/" + name);
            if (!name.equalsIgnoreCase(login(user)) || (mustBeHuman && !human(user))) {
                throw new IOException("unexpected configured GitHub user identity");
            }
            long id = id(user, "id");
            bindings.put("user:" + name, id);
            ids.add(id);
        }
        return ids;
    }

    private boolean authorized(Authorization auth, JsonNode user) throws IOException, InterruptedException {
        if (!human(user)) {
            return false;
        }
        long id = id(user, "id");
        if (auth.excluded.contains(id)) {
            return false;
        }
        if (auth.users.contains(id)) {
            return true;
        }
        Boolean cached = auth.checked.get(id);
        if (cached != null) {
            return cached;
        }
        for (var team : auth.teams) {
            String memberLogin = team.members.get(id);
            if (memberLogin == null) {
                continue;
            }
            var membership = api.get(team.path + "/memberships/" + memberLogin);
            String state = text(membership, "state");
            if ("active".equals(state)) {
                // The membership resource keys on login, not ID. Verify that login still belongs to this actor.
                var current = api.get("/users/" + memberLogin);
                if (id(current, "id") != id || !human(current) || !memberLogin.equalsIgnoreCase(login(current))) {
                    throw new IOException("GitHub team member identity changed");
                }
                auth.checked.put(id, true);
                return true;
            }
            if (!"pending".equals(state)) {
                throw new IOException("unexpected GitHub team membership state");
            }
        }
        auth.checked.put(id, false);
        return false;
    }

    private Scan scan(Repository repo,
            Authorization auth,
            Instant baseline,
            int thread,
            boolean revalidate) throws IOException, InterruptedException {
        var open = new HashMap<Integer, Boolean>();
        if (thread == 0) {
            for (var issue : repositoryPages(repo, "/issues", "?state=open&per_page=100")) {
                if (!"open".equals(text(issue, "state")) || open.putIfAbsent(integer(issue, "number"), isPull(issue)) != null) {
                    throw new IOException("inconsistent open issue listing");
                }
            }
        } else {
            var issue = api.get(repo.path + "/issues/" + thread);
            if (integer(issue, "number") != thread) {
                throw new IOException("unexpected issue number");
            }
            if ("open".equals(text(issue, "state"))) {
                open.put(thread, isPull(issue));
            } else if (!"closed".equals(text(issue, "state"))) {
                throw new IOException("unexpected issue state");
            }
        }
        var revisions = new LinkedHashMap<Source, Revision>();
        var approvals = new LinkedHashMap<Source, Approved>();
        var seen = new HashSet<Source>();
        int candidates = 0;
        for (var kind : Kind.values()) {
            if (open.isEmpty() || (kind == Kind.REVIEW && !open.containsValue(true))) {
                continue;
            }
            String endpoint = thread == 0 ? kind.comments() : kind.threadComments(thread);
            for (var comment : repositoryPages(repo, endpoint, PAGE)) {
                int number = thread(repo, kind, comment);
                if (thread != 0 && number != thread) {
                    throw new IOException("comment belongs to another thread");
                }
                if (!open.containsKey(number) || (kind == Kind.REVIEW && !open.get(number))) {
                    continue;
                }
                Source source = new Source(kind, id(comment, "id"));
                if (!seen.add(source)) {
                    throw new IOException("duplicate GitHub comment during pagination");
                }
                var revision = revision(source, number, auth, comment);
                if (revision == null) {
                    continue;
                }
                if (++candidates > CANDIDATE_LIMIT) {
                    throw new IOException("GitHub scan exceeds candidate limit");
                }
                revisions.put(source, revision);
                var approval = approval(repo, auth, baseline, revision, comment);
                if (approval != null) {
                    approvals.put(source, new Approved(revision, approval));
                }
            }
        }
        if (revalidate && !approvals.isEmpty()) {
            // Ensure no candidate text changed while reactions/authorization were being fetched.
            for (var approved : approvals.values()) {
                var original = approved.revision();
                var latest = api.get(repo.path + original.source().path());
                if (thread(repo, original.source().kind(), latest) != thread || id(latest, "id") != original
                        .source()
                        .id() || !original.equals(revision(original.source(), thread, auth, latest))) {
                    throw new IOException("GitHub comment changed during revalidation; retry preview");
                }
            }
            var latest = api.get(repo.path + "/issues/" + thread);
            if (integer(latest, "number") != thread || !"open".equals(text(latest, "state")) || !Boolean
                    .valueOf(isPull(latest))
                    .equals(open.get(thread))) {
                throw new IOException("GitHub thread changed during revalidation");
            }
        }
        return new Scan(revisions, approvals);
    }

    private @Nullable Approval approval(Repository repo,
            Authorization auth,
            Instant baseline,
            Revision revision,
            JsonNode comment) throws IOException, InterruptedException {
        // REST exposes the original author, not the editor of the current text.
        if (revision.updated().isAfter(baseline) && revision
                .updated()
                .equals(time(comment, "created_at")) && authorized(auth, comment.path("user"))) {
            return new Approval(revision.author(), null, revision.updated());
        }
        var count = comment.path("reactions").path("+1");
        if (count.isIntegralNumber() && count.canConvertToLong() && count.longValue() == 0) {
            return null;
        }
        var qualifying = new ArrayList<Approval>();
        var seen = new HashSet<Long>();
        for (var reaction : repositoryPages(repo, revision.source().path() + "/reactions", "?content=%2B1&per_page=100")) {
            long id = id(reaction, "id");
            if (!seen.add(id) || !"+1".equals(text(reaction, "content"))) {
                throw new IOException("inconsistent GitHub reaction listing");
            }
            Instant at = time(reaction, "created_at");
            var user = reaction.path("user");
            if (at.isAfter(revision.updated()) && at.isAfter(baseline) && authorized(auth, user)) {
                qualifying.add(new Approval(id(user, "id"), id, at));
            }
        }
        return qualifying
                .stream()
                .min(Comparator.comparing(Approval::at).thenComparing(a -> java.util.Objects.requireNonNull(a.reaction())))
                .orElse(null);
    }

    private List<JsonNode> repositoryPages(Repository repo, String path, String query) throws IOException, InterruptedException {
        return api.pages(repo.path + path + query, "/repositories/" + repo.id + path);
    }

    private static @Nullable Revision revision(Source source, int thread, Authorization auth, JsonNode comment) throws IOException {
        var user = comment.path("user");
        var app = comment.path("performed_via_github_app");
        if (!human(user) || !(app.isMissingNode() || app.isNull())) {
            return null;
        }
        long author = id(user, "id");
        if (auth.excluded.contains(author)) {
            return null;
        }
        String body = text(comment, "body");
        if (body.isBlank()) {
            return null;
        }
        var updated = time(comment, "updated_at");
        if (updated.isBefore(time(comment, "created_at"))) {
            throw new IOException("invalid GitHub comment revision timestamp");
        }
        return new Revision(source, thread, author, updated, body, GithubStore.hash(body));
    }

    private static int thread(Repository repo, Kind kind, JsonNode comment) throws IOException {
        String field = kind == Kind.ISSUE ? "issue_url" : "pull_request_url";
        String prefix = (GITHUB + repo.path + (kind == Kind.ISSUE ? "/issues/" : "/pulls/"));
        String url = text(comment, field);
        if (!url.regionMatches(true, 0, prefix, 0, prefix.length())) {
            throw new IOException("GitHub comment has an unexpected thread URL");
        }
        try {
            int number = Integer.parseInt(url.substring(prefix.length()));
            if (number > 0 && url.substring(prefix.length()).equals(Integer.toString(number))) {
                return number;
            }
        } catch (NumberFormatException ignored) {
            // Do not leak response fields in diagnostics.
        }
        throw new IOException("GitHub comment has an invalid thread number");
    }

    private static boolean isPull(JsonNode issue) throws IOException {
        var pull = issue.path("pull_request");
        if (!(pull.isMissingNode() || pull.isNull() || pull.isObject())) {
            throw new IOException("invalid pull request marker");
        }
        return pull.isObject();
    }

    private static boolean human(JsonNode user) {
        return "User".equals(user.path("type").stringValue(null));
    }

    private static long id(JsonNode node, String field) throws IOException {
        var id = node.path(field);
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            throw new IOException("missing GitHub numeric identity");
        }
        return id.longValue();
    }

    private static int integer(JsonNode node, String field) throws IOException {
        long value = id(node, field);
        if (value > Integer.MAX_VALUE) {
            throw new IOException("out-of-range GitHub number");
        }
        return (int) value;
    }

    private static String login(JsonNode node) throws IOException {
        String login = text(node, "login");
        if (!LOGIN.matcher(login).matches()) {
            throw new IOException("invalid GitHub login");
        }
        return login;
    }

    private static String text(JsonNode node, String field) throws IOException {
        String value = node.path(field).stringValue(null);
        if (value == null) {
            throw new IOException("missing GitHub response field");
        }
        return value;
    }

    private static Instant time(JsonNode node, String field) throws IOException {
        try {
            return Instant.parse(text(node, field));
        } catch (DateTimeParseException e) {
            throw new IOException("invalid GitHub timestamp");
        }
    }
}
