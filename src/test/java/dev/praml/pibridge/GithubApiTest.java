package dev.praml.pibridge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubApiTest {
    private static final String ISSUES = "/repos/acme/demo/issues";
    private static final Instant NOW = Instant.parse("2025-01-01T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void runsGhWithFixedArgumentsAndNoInheritedCredentials() throws Exception {
        try (var mock = new Mock()) {
            var fake = FakeGh.launcher(dir, mock.server.getAddress());
            // Fake gh asserts the subprocess has no token, endpoint or config overrides.
            var env = Map.of("PI_BRIDGE_GH", fake.toString(), "GH_TOKEN", "synthetic", "GH_HOST", "other.invalid");
            var api = GithubApi.configure(env, CLOCK);
            mock.add(200, "{\"type\":\"User\",\"id\":100}");
            mock.add(200, "{}");
            mock.add(201, "{}");
            assertEquals(100L, api.get("/user").path("id").longValue());
            var before = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            var serverTime = api.serverTime(ISSUES);
            assertFalse(serverTime.isBefore(before));
            assertFalse(serverTime.isAfter(Instant.now()));
            api.react(ISSUES + "/comments/101/reactions", "eyes");
            assertEquals(List.of("GET /user", "GET " + ISSUES, "POST " + ISSUES + "/comments/101/reactions"), mock.requests);
            assertEquals("{\"content\": \"eyes\"}", mock.bodies.getLast());
            assertThrows(IOException.class, () -> api.react(ISSUES, "+1"));
        }
    }

    @Test
    void paginationFollowsScopedLinksAndChecksArrayAndLimits() throws Exception {
        try (var mock = new Mock()) {
            var api = api(mock);
            String link = "<https://api.github.com/repositories/1/issues?per_page=2&page=2>; rel=\"next\"";
            mock.add(200, "[1,2]", Map.of("Link", link));
            mock.add(200, "[3]");
            assertEquals(List.of(1, 2, 3), api
                    .pages(ISSUES + "?per_page=2", "/repositories/1/issues")
                    .stream()
                    .map(item -> item.asInt())
                    .toList());
            assertEquals("GET " + ISSUES + "?per_page=2&page=2", mock.requests.getLast());
            for (int i = 2; i < 22; i++) {
                mock.add(200, "[1]", Map.of("Link", "<" + ISSUES + "?page=" + i + ">; rel=\"next\""));
            }
            assertThrows(IOException.class, () -> api.pages(ISSUES, null));
            mock.add(200, "{}");
            assertThrows(IOException.class, () -> api.pages(ISSUES, null));
        }
    }

    @Test
    void rejectsUnsafeLinksWithoutRequestingThem() throws Exception {
        try (var mock = new Mock()) {
            var api = api(mock);
            var targets = List.of("http://api.github.com" + ISSUES, "https://evil.invalid" + ISSUES, // origin
                    "https://api.github.com:444" + ISSUES, "https://user@api.github.com" + ISSUES, // authority
                    "https://api.github.com" + ISSUES + "?next=https://evil.invalid", // gh absolute endpoint shorthand
                    "/repositories/5/issues", ISSUES + "#fragment", ISSUES + "/../issues");
            for (String target : targets) {
                mock.add(200, "[]", Map.of("Link", "<" + target + ">; rel=\"next\""));
                assertThrows(IOException.class, () -> api.pages(ISSUES, null));
            }
            assertEquals(targets.size(), mock.requests.size());
        }
    }

    @Test
    void rejectsInvalidInputAndResponseWithoutLeakingDiagnostics() throws Exception {
        try (var mock = new Mock()) {
            var api = api(mock);
            var paths = List.of("/repos/../issues", "//host", "/repos/%2f/issues", "https://host/", ISSUES + "?q=%ZZ");
            for (String path : paths) {
                assertThrows(IOException.class, () -> api.get(path));
            }
            assertTrue(mock.requests.isEmpty());
            mock.add(200, "{\"id\":1,\"id\":2}");
            assertThrows(IOException.class, () -> api.get(ISSUES));
            mock.add(200, "{}{} SYNTHETIC_PRIVATE");
            assertFalse(assertThrows(IOException.class, () -> api.get(ISSUES)).toString().contains("SYNTHETIC_PRIVATE"));
            mock.add(403, "{\"message\":\"SYNTHETIC_PRIVATE\"}");
            var failure = assertThrows(GithubApi.ApiException.class, () -> api.get(ISSUES));
            assertEquals(403, failure.statusCode());
            assertFalse(failure.rateLimited());
            assertFalse(failure.toString().contains("SYNTHETIC_PRIVATE"));
            assertFalse(failure.toString().contains("synthetic-private-diagnostic"));
        }
    }

    @Test
    void handlesRateLimitAndTreatsRedirectOrIncompleteGhOutputAsFailure() throws Exception {
        try (var mock = new Mock()) {
            var api = api(mock);
            var headers = Map.of("Retry-After", "37", "X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "1735689677");
            mock.add(403, "{\"message\":\"rate limit exceeded\"}", headers);
            var failure = assertThrows(GithubApi.ApiException.class, () -> api.get(ISSUES));
            assertTrue(failure.rateLimited());
            assertEquals(NOW.plusSeconds(77), failure.retryAt().orElseThrow());
            mock.add(302, "{}", Map.of("Location", "https://evil.invalid"));
            assertEquals(302, assertThrows(GithubApi.ApiException.class, () -> api.get(ISSUES)).statusCode());
            assertThrows(IOException.class, () -> new GithubApi(Path.of("/bin/false"), dir, CLOCK, Map.of()).get(ISSUES));
        }
    }

    @Test
    void boundsGhOutputAndFullBodyDeadline() throws Exception {
        try (var mock = new Mock()) {
            var api = api(mock);
            mock.add(200, "x".repeat(4 * 1024 * 1024 + 1));
            assertThrows(IOException.class, () -> api.get(ISSUES));
            mock.responses.add(new Response(200, "{}", Map.of(), Duration.ofSeconds(4)));
            assertThrows(HttpTimeoutException.class, () -> api.within(Duration.ofSeconds(1), () -> api.get(ISSUES)));
        }
    }

    private GithubApi api(Mock mock) throws IOException {
        return new GithubApi(FakeGh.launcher(dir, mock.server.getAddress()), dir, CLOCK, Map.of());
    }

    private record Response(int code, String body, Map<String, String> headers, Duration delay) {
    }

    private static final class Mock implements AutoCloseable {
        private final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        private final ConcurrentLinkedQueue<Response> responses = new ConcurrentLinkedQueue<>();
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private final List<String> bodies = new CopyOnWriteArrayList<>();

        Mock() throws IOException {
            server.createContext("/", this::handle);
            server.start();
        }

        void add(int code, String body) {
            add(code, body, Map.of());
        }

        void add(int code, String body, Map<String, String> headers) {
            responses.add(new Response(code, body, headers, Duration.ZERO));
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                var item = responses.remove();
                item.headers.forEach(exchange.getResponseHeaders()::set);
                byte[] body = item.body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(item.code, body.length);
                Thread.sleep(item.delay);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
