package dev.praml.pibridge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiBridgeTest.launcher;
import static dev.praml.pibridge.PiRpc.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubIntakeTest {
    private static final String REPO = "/repos/acme/demo";
    private static final String OTHER = "/repos/external/second";
    private static final String ISSUE = "/issues/comments";
    private static final String REVIEW = "/pulls/comments";
    private static final String MEMBERS = "/organizations/80/team/81/members";
    private static final String MEMBERSHIP = MEMBERS + "hips/team-user";
    private static final ObjectNode ALICE = user(101, "alice", "User");
    private static final ObjectNode TEAM_USER = user(102, "team-user", "User");
    private static final ObjectNode OUTSIDER = user(103, "outsider", "User");
    private static final ObjectNode WORKER = user(104, "worker-user", "User");
    private static final ObjectNode BOT = user(105, "mock[bot]", "Bot");
    private static String keyMaterial;

    @TempDir
    Path dir;
    private Path key;
    private QueueDatabase database;
    private TaskQueue queue;
    private FakeClock clock;
    private Instant origin;

    @BeforeAll
    static void generateKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var key = generator.generateKeyPair().getPrivate();
        keyMaterial = GithubApiTest.encodePem("PRIVATE KEY", key.getEncoded());
    }

    @BeforeEach
    void setup() throws Exception {
        key = Files.createFile(dir.resolve("fake.pem"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(key, keyMaterial);
        database = new QueueDatabase(dir.resolve("queue"));
        queue = new TaskQueue(database);
        // HttpServer supplies the real HTTP Date; anchor synthetic events safely after that baseline.
        origin = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(60);
        clock = new FakeClock(origin);
    }

    @Test
    void baselineAndScopedCrossOrganizationUnionDoNotIngestBodiesOrBots() throws Exception {
        try (var mock = new Mock(origin); var api = api(mock)) {
            var config = config(Duration.ZERO, true);
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var resolved = intake.resolve();
            var repo = selected(resolved, REPO);
            var external = selected(resolved, OTHER);
            intake.poll(repo);
            intake.poll(external);
            assertFalse(mock.requested.contains(REPO + ISSUE));

            var old = comment(REPO, false, 1, ALICE, "old comment", -100);
            var implicit = comment(REPO, false, 2, ALICE, "listed user", 2);
            var bot = comment(REPO, false, 3, BOT, "bot instruction", 2);
            var worker = comment(REPO, false, 4, WORKER, "worker instruction", 3);
            var viaApp = comment(REPO, false, 5, ALICE, "app instruction", 3);
            viaApp.putObject("performed_via_github_app").put("id", 199);
            var outsider = comment(REPO, true, 6, OUTSIDER, "review instruction", 4);
            var secondRepo = comment(OTHER, false, 7, ALICE, "other section instruction", 3);
            mock.comments(REPO, false, old, implicit, bot, worker, viaApp);
            mock.comments(REPO, true, outsider);
            mock.comments(OTHER, false, secondRepo);
            mock.reactions(REPO, true, 6, reaction(77, TEAM_USER, 5));
            clock.advance(10);
            intake.poll(repo);
            intake.poll(external);
            var batch = Objects.requireNonNull(store.ready(1, 7, clock.instant()));
            assertEquals(List.of("listed user", "review instruction"), batch.revisions().stream().map(GithubStore.Revision::text).toList());
            assertNull(store.ready(2, 7, clock.instant()));
            assertTrue(mock.requested.contains(MEMBERSHIP));
            assertTrue(mock.requested.contains(REPO + REVIEW));
            assertTrue(mock.posts.contains(REPO + REVIEW + "/6/reactions:eyes"));
            assertEquals(List.of(), queue.list(null));
        }
    }

    @Test
    void debounceSurvivesRestartAndAtomicHandoffAllowsNextBatchDuringRun() throws Exception {
        try (var mock = new Mock(origin); var api = api(mock)) {
            var config = config(Duration.ofSeconds(60), false);
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var repo = selected(intake.resolve(), REPO);
            intake.poll(repo);
            var first = comment(REPO, false, 11, OUTSIDER, "first", 5);
            var second = comment(REPO, true, 12, ALICE, "second", 10);
            mock.comments(REPO, false, first);
            mock.reactions(REPO, false, 11, reaction(21, TEAM_USER, 5), reaction(22, TEAM_USER, 6));
            clock.advance(12);
            intake.poll(repo);
            assertNull(store.ready(1, 7, clock.instant()));
            clock.advance(30);
            mock.comments(REPO, true, second);
            intake.poll(repo);
            clock.advance(29);
            mock.reactions(REPO, false, 11, reaction(23, ALICE, 45), reaction(22, TEAM_USER, 6));
            intake.poll(repo); // Extra approvals for the same revision must not reset the deadline.
            var restartedQueue = new TaskQueue(new QueueDatabase(dir.resolve("queue")));
            store = new GithubStore(restartedQueue);
            intake = new GithubIntake(config, api, store, clock);
            clock.advance(30);
            assertNull(store.ready(1, 7, clock.instant()));
            clock.advance(1);
            var batch = Objects.requireNonNull(intake.refresh(repo, 7));
            assertEquals(List.of("first", "second"), batch.revisions().stream().map(GithubStore.Revision::text).toList());
            assertNull(GithubCli.claim(config, api, clock, "acme/demo", 7, "0".repeat(64), restartedQueue, "owner"));
            assertEquals(List.of(), restartedQueue.list(null));

            try (var connection = database.connect(); var sql = connection.createStatement()) {
                sql.executeUpdate("""
                        CREATE TRIGGER stop_handoff BEFORE UPDATE OF task ON github_revision BEGIN SELECT RAISE(ABORT,'test'); END
                        """);
            }
            var currentStore = store;
            assertThrows(SQLException.class, () -> currentStore.handoff(batch, "owner", clock.instant()));
            assertEquals(List.of(), restartedQueue.list(null));
            assertEquals(batch, store.ready(1, 7, clock.instant()));
            try (var connection = database.connect(); var sql = connection.createStatement()) {
                sql.executeUpdate("DROP TRIGGER stop_handoff");
            }
            var handoff = GithubCli.claim(config, api, clock, "acme/demo", 7, batch.digest(), restartedQueue, "owner");
            var claim = Objects.requireNonNull(handoff);
            assertEquals(batch.prompt(), claim.prompt());
            assertEquals(TaskQueue.State.RUNNING, restartedQueue.status(claim.id()).task().state());
            assertNull(restartedQueue.claim("ordinary-worker"));
            assertNull(store.handoff(batch, "owner", clock.instant()));

            var third = comment(REPO, false, 13, ALICE, "third", 110);
            mock.comments(REPO, false, first, third);
            clock.advance(10);
            intake.poll(repo);
            assertTrue(mock.posts.contains(REPO + ISSUE + "/11/reactions:rocket"));
            assertTrue(restartedQueue.finish(claim, TaskQueue.Outcome.success(JSON.createObjectNode()), false));
            clock.advance(60);
            intake.poll(repo);
            assertTrue(mock.posts.contains(REPO + ISSUE + "/11/reactions:hooray"));
            var next = Objects.requireNonNull(intake.refresh(repo, 7));
            assertEquals(List.of("third"), next.revisions().stream().map(GithubStore.Revision::text).toList());
            var refusal = assertThrows(TaskQueue.Refusal.class, () -> restartedQueue.submit("unsafe", claim.id(), null));
            assertEquals(TaskQueue.Refusal.Kind.GITHUB_RETRY, refusal.kind);
        }
    }

    @Test
    void editsAndRevocationsInvalidateReviewedDigestAndApiUncertaintyPreventsClaim() throws Exception {
        try (var mock = new Mock(origin); var api = api(mock)) {
            var config = config(Duration.ZERO, false);
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var repo = selected(intake.resolve(), REPO);
            intake.poll(repo);
            var original = comment(REPO, false, 1, OUTSIDER, "original", 2);
            mock.comments(REPO, false, original);
            mock.reactions(REPO, false, 1, reaction(5, TEAM_USER, 2), reaction(6, OUTSIDER, 3), reaction(7, BOT, 3));
            clock.advance(5);
            assertNull(intake.refresh(repo, 7)); // Equal timestamp, nonmember, bot.
            mock.reactions(REPO, false, 1, reaction(8, TEAM_USER, 3));
            var first = Objects.requireNonNull(intake.refresh(repo, 7));
            mock.put(MEMBERSHIP, 503, "{\"message\":\"synthetic-private-diagnostic\"}");
            assertThrows(IOException.class, () -> GithubCli.claim(config, api, clock, "acme/demo", 7, first.digest(), queue, "worker"));
            assertTrue(queue.list(null).isEmpty());
            mock.put(MEMBERSHIP, 200, "{\"state\":\"pending\"}");
            assertNull(intake.refresh(repo, 7));
            mock.put(MEMBERSHIP, 200, "{\"state\":\"active\"}");
            mock.reactions(REPO, false, 1);
            assertNull(intake.refresh(repo, 7));
            mock.reactions(REPO, false, 1, reaction(8, TEAM_USER, 3));
            var edited = original.deepCopy().put("body", "edited").put("updated_at", origin.plusSeconds(3).toString());
            mock.comments(REPO, false, edited);
            assertNull(intake.refresh(repo, 7));
            mock.reactions(REPO, false, 1, reaction(9, TEAM_USER, 4));
            assertNull(GithubCli.claim(config, api, clock, "acme/demo", 7, first.digest(), queue, "worker"));
            var newBatch = Objects.requireNonNull(intake.refresh(repo, 7));
            assertEquals("edited", newBatch.revisions().getFirst().text());
            mock.comments(REPO, false); // Deletion.
            assertNull(GithubCli.claim(config, api, clock, "acme/demo", 7, newBatch.digest(), queue, "worker"));
            assertTrue(queue.list(null).isEmpty());
        }
    }

    @Test
    void rejectsDuplicateResolvedIdsAndAReboundRepository() throws Exception {
        try (var mock = new Mock(origin); var api = api(mock)) {
            var intake = new GithubIntake(config(Duration.ZERO, true), api, new GithubStore(queue), clock);
            assertEquals(2, intake.resolve().size());
            mock.put(OTHER, 200, "{\"id\":1,\"full_name\":\"acme/demo\"}");
            assertThrows(IOException.class, intake::resolve);
            mock.put(OTHER, 200, "{\"id\":3,\"full_name\":\"external/second\"}");
            assertThrows(SQLException.class, intake::resolve);
        }
    }

    @Test
    void numericPaginationAndExplicitOneShotSyntheticExecution() throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var mock = new Mock(origin); var api = api(mock); var err = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            var config = config(Duration.ZERO, false);
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var repo = selected(intake.resolve(), REPO);
            intake.poll(repo);
            var comment = comment(REPO, false, 1, ALICE, "approved fixture", 2);
            mock.comments(REPO, false, comment);
            String next = "<" + mock.origin() + "/repositories/1/issues/comments?per_page=100&page=2>; rel=\"next\"";
            mock.put(REPO + ISSUE + "?per_page=100", 200, "[]", next);
            mock.put(REPO + ISSUE + "?per_page=100&page=2", 200, JSON.createArrayNode().add(comment).toString());
            clock.advance(10);
            intake.poll(repo);
            assertTrue(mock.requested.contains(REPO + ISSUE + "?per_page=100&page=2"));
            assertTrue(queue.list(null).isEmpty());
            var batch = Objects.requireNonNull(intake.refresh(repo, 7));
            var local = queue.submit("trusted-local", null, "not part of GitHub");
            var pi = launcher(dir, "prompt");
            var execution = PiExecution.configure(pi.toString(), Map.of(), "10");
            var worker = new LocalWorker(execution, 1, err);
            var gate = gate(config, api, batch.digest());
            var task = worker.runGithub(database, gate);
            assertNotNull(task);
            assertEquals(TaskQueue.State.SUCCEEDED, task.state());
            assertEquals(TaskQueue.State.QUEUED, queue.status(local.id()).task().state());
            assertEquals(batch.prompt(), Objects.requireNonNull(queue.status(task.id()).result()).path("text").path(0).stringValue());
            assertNull(intake.refresh(repo, 7));
        }
    }

    @Test
    void incompleteRefreshTimesOutAndReleasesBothLocksWithoutClaiming() throws Exception {
        var config = config(Duration.ZERO, false);
        var buffer = new ByteArrayOutputStream();
        try (var mock = new Mock(origin); var api = api(mock); var err = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var repo = selected(intake.resolve(), REPO);
            intake.poll(repo);
            var first = comment(REPO, false, 1, ALICE, "previously approved", 2);
            mock.comments(REPO, false, first);
            clock.advance(10);
            var reviewed = Objects.requireNonNull(intake.refresh(repo, 7));
            var newComment = comment(REPO, false, 2, OUTSIDER, "unverified", 3);
            mock.comments(REPO, false, first, newComment);
            mock.delayPath = REPO + ISSUE + "/2/reactions";
            var execution = PiExecution.configure(launcher(dir, "prompt").toString(), Map.of(), "10");
            var worker = new LocalWorker(execution, 1, err);
            var gate = gate(config, api, reviewed.digest());
            assertThrows(HttpTimeoutException.class, () -> worker.runGithub(database, (shared, owner) -> {
                var lock = database.lockGithub();
                try (lock) {
                    return api.within(Duration.ofSeconds(1), () -> gate.claim(shared, owner));
                }
            }));
            assertTrue(mock.requested.contains(mock.delayPath));
            assertTrue(queue.list(null).isEmpty());
            assertEquals(reviewed, store.ready(1, 7, clock.instant()));
            var github = database.lockGithub();
            var workerLock = database.lockWorker();
            try (github; workerLock) {
                assertTrue(queue.list(null).isEmpty());
            }
        }
    }

    @Test
    void forbiddenStatusAndEditedAuthorDoNotBlockOtherObservations() throws Exception {
        try (var mock = new Mock(origin); var api = api(mock)) {
            var config = config(Duration.ZERO, true);
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var resolved = intake.resolve();
            var first = selected(resolved, REPO);
            var other = selected(resolved, OTHER);
            intake.poll(first);
            intake.poll(other);
            var edited = comment(REPO, false, 1, ALICE, "moderator edit", 2).put("updated_at", origin.plusSeconds(3).toString());
            var unchanged = comment(REPO, false, 2, ALICE, "authorized", 3);
            mock.comments(REPO, false, edited, unchanged);
            mock.comments(OTHER, false, comment(OTHER, false, 3, OUTSIDER, "other section", 3));
            mock.deniedPost = REPO + ISSUE + "/2/reactions";
            clock.advance(10);
            intake.poll(first);
            intake.poll(other);
            assertTrue(mock.posts.contains(mock.deniedPost + ":eyes"));
            var collected = Objects.requireNonNull(store.ready(1, 7, clock.instant()));
            assertEquals(List.of("authorized"), collected.revisions().stream().map(GithubStore.Revision::text).toList());
            assertNotNull(store.ready(2, 7, clock.instant()));
        }
    }

    private LocalWorker.GithubGate gate(GithubConfig config, GithubApi api, String digest) {
        return (shared, owner) -> GithubCli.claim(config, api, clock, "acme/demo", 7, digest, shared, owner);
    }

    private GithubConfig config(Duration debounce, boolean second) {
        var teams = Set.of("third/platform");
        var first = new GithubConfig.Section(List.of("acme/demo"), Set.of("alice"), teams, Duration.ofSeconds(15), debounce);
        var other = new GithubConfig.Section(List.of("external/second"), Set.of("outsider"), Set.of(), Duration.ofSeconds(2), debounce);
        return new GithubConfig(123L, key, Set.of("worker-user"), second ? Map.of("a", first, "b", other) : Map.of("a", first));
    }

    private GithubApi api(Mock mock) throws IOException {
        return new GithubApi(123L, key, clock, mock.origin());
    }

    private static GithubIntake.Repository selected(List<GithubIntake.Repository> repositories, String path) {
        return repositories.stream().filter(repo -> repo.path().equals(path)).findFirst().orElseThrow();
    }

    private ObjectNode comment(String repo, boolean review, int id, ObjectNode user, String body, int timestamp) {
        var node = JSON.createObjectNode().put("id", id).put("body", body);
        node.set("user", user);
        node.put(review ? "pull_request_url" : "issue_url", "https://api.github.com" + repo + (review ? "/pulls/7" : "/issues/7"));
        node.put("updated_at", origin.plusSeconds(timestamp).toString()).put("created_at", origin.plusSeconds(timestamp).toString());
        return node;
    }

    private ObjectNode reaction(int id, ObjectNode user, int timestamp) {
        var node = JSON.createObjectNode().put("id", id).put("content", "+1").put("created_at", origin.plusSeconds(timestamp).toString());
        node.set("user", user);
        return node;
    }

    private static ObjectNode user(int id, String login, String type) {
        return JSON.createObjectNode().put("id", id).put("login", login).put("type", type);
    }

    private static final class FakeClock extends Clock {
        private Instant now;

        FakeClock(Instant initial) {
            now = initial;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        void advance(long seconds) {
            now = now.plusSeconds(seconds);
        }
    }

    private record Response(int code, String json, @Nullable String next) {
    }

    private static final class Mock implements AutoCloseable {
        private static final String THREAD = "{\"number\":7,\"state\":\"open\",\"pull_request\":{},\"body\":\"unapproved issue body\"}";
        private final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        private final Map<String, Response> responses = new ConcurrentHashMap<>();
        private final List<String> requested = new CopyOnWriteArrayList<>();
        private final List<String> posts = new CopyOnWriteArrayList<>();

        private final Instant origin;
        private volatile String delayPath = "";
        private volatile String deniedPost = "";

        Mock(Instant origin) throws IOException {
            this.origin = origin;
            for (String repo : List.of(REPO, OTHER)) {
                int id = REPO.equals(repo) ? 1 : 2;
                put(repo + "/installation", 200, "{\"id\":" + (10 + id) + "}");
                put(repo, 200, "{\"id\":" + id + ",\"full_name\":\"" + repo.substring("/repos/".length()) + "\"}");
                put(repo + "/issues", 200, "[" + THREAD + "]");
                put(repo + "/issues/7", 200, THREAD);
                comments(repo, false);
                comments(repo, true);
            }
            put("/orgs/third/installation", 200, "{\"id\":30}");
            put("/orgs/third/teams/platform", 200, "{\"id\":81,\"slug\":\"platform\",\"organization\":{\"id\":80,\"login\":\"third\"}}");
            put(MEMBERS, 200, JSON.createArrayNode().add(TEAM_USER).toString());
            put(MEMBERSHIP, 200, "{\"state\":\"active\"}");
            for (var user : List.of(ALICE, TEAM_USER, OUTSIDER, WORKER)) {
                put("/users/" + user.path("login").stringValue(), 200, user.toString());
            }
            server.createContext("/", this::handle);
            server.start();
        }

        URI origin() {
            String host = server.getAddress().getAddress() instanceof java.net.Inet6Address ? "[::1]" : "127.0.0.1";
            return URI.create("http://" + host + ":" + server.getAddress().getPort());
        }

        void comments(String repo, boolean review, ObjectNode... comments) {
            var listing = JSON.createArrayNode();
            String kind = review ? REVIEW : ISSUE;
            for (var comment : comments) {
                listing.add(comment);
                put(repo + kind + "/" + comment.path("id").intValue(), 200, comment.toString());
            }
            put(repo + kind, 200, listing.toString());
            put(repo + (review ? "/pulls/7/comments" : "/issues/7/comments"), 200, listing.toString());
        }

        void reactions(String repo, boolean review, int comment, ObjectNode... reactions) {
            var listing = JSON.createArrayNode();
            List.of(reactions).forEach(listing::add);
            put(repo + (review ? REVIEW : ISSUE) + "/" + comment + "/reactions", 200, listing.toString());
        }

        void put(String path, int code, String json) {
            put(path, code, json, null);
        }

        void put(String path, int code, String json, @Nullable String next) {
            responses.put(path, new Response(code, json, next));
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                var uri = exchange.getRequestURI();
                String path = uri.getPath();
                requested.add(path);
                if (path.equals(delayPath)) {
                    try {
                        Thread.sleep(Duration.ofSeconds(3));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (uri.getRawQuery() != null) {
                    requested.add(uri.toString());
                }
                Response response;
                if (path.matches("/app/installations/(11|12|30)/access_tokens")) {
                    String id = path.substring("/app/installations/".length(), path.lastIndexOf('/'));
                    String body = JSON
                            .createObjectNode()
                            .put("token", "synthetic-" + id)
                            .put("expires_at", origin.plusSeconds(3600).toString())
                            .toString();
                    response = new Response(201, body, null);
                } else if ("POST".equals(exchange.getRequestMethod()) && path.endsWith("/reactions")) {
                    var data = JSON.readTree(exchange.getRequestBody());
                    posts.add(path + ":" + data.path("content").stringValue());
                    response = new Response(path.equals(deniedPost) ? 403 : 201, "{}", null);
                } else {
                    var fallback = path.endsWith("/reactions") ? new Response(200, "[]", null) : new Response(404, "{}", null);
                    response = responses.getOrDefault(uri.toString(), responses.getOrDefault(path, fallback));
                    String auth = exchange.getRequestHeaders().getFirst("Authorization");
                    boolean teamRoute = path.startsWith("/organizations/");
                    boolean orgRoute = path.startsWith("/orgs/") && !path.endsWith("/installation");
                    if ((teamRoute || orgRoute) && !"Bearer synthetic-30".equals(auth)) {
                        response = new Response(403, "{}", null);
                    }
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (response.next != null) {
                    exchange.getResponseHeaders().set("Link", response.next);
                }
                byte[] body = response.json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(response.code, body.length);
                exchange.getResponseBody().write(body);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
