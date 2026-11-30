package dev.praml.pibridge;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubApiTest {
    private static final String ISSUES = "/repos/acme/demo/issues";
    private static final String TEAM = "/orgs/other/teams/platform/memberships/someone";
    private static final Instant NOW = Instant.parse("2025-01-01T00:00:00Z");
    private static final long APP_ID = 123;
    private static final JsonMapper JSON = JsonMapper.shared();
    private static KeyPair keys;

    @TempDir
    Path dir;
    private Path pem;

    @BeforeAll
    static void generateKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
    }

    @BeforeEach
    void makePem() throws IOException {
        pem = writePem("app.pem", "PRIVATE KEY", keys.getPrivate().getEncoded());
    }

    @Test
    void authenticatesWithSignedJwtAndCachesDistinctInstallationTokens() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.add(200, "{\"id\":11}");
            mock.add(200, "{\"id\":22}");
            mock.token("test-repo-token", NOW.plusSeconds(3600));
            mock.add(200, "[]");
            mock.token("test-org-token", NOW.plusSeconds(3600));
            mock.add(200, "{\"state\":\"active\"}");
            mock.add(201, "{}");
            mock.add(200, "{}");

            long repo = api.repositoryInstallation("acme/demo");
            long org = api.organizationInstallation("other");
            assertEquals(11, repo);
            assertEquals(22, org);
            assertTrue(api.get(repo, ISSUES).isArray());
            assertEquals("active", api.get(org, TEAM).path("state").stringValue());
            api.react(repo, ISSUES + "/comments/101/reactions", "+1");
            Instant before = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            Instant date = api.serverTime(repo, ISSUES + "?per_page=1");
            assertFalse(date.isBefore(before));
            assertFalse(date.isAfter(Instant.now()));

            var requests = mock.requests;
            var discovery = List.of("/repos/acme/demo/installation", "/orgs/other/installation");
            var issueAccess = List.of("/app/installations/11/access_tokens", ISSUES);
            var teamAccess = List.of("/app/installations/22/access_tokens", TEAM);
            var uses = List.of(ISSUES + "/comments/101/reactions", ISSUES + "?per_page=1");
            var paths = java.util.stream.Stream.of(discovery, issueAccess, teamAccess, uses).flatMap(List::stream).toList();
            assertEquals(paths, requests.stream().map(Request::path).toList());
            for (int i : new int[]{0, 1, 2, 4}) {
                assertJwt(requests.get(i).authorization());
            }
            for (int i : new int[]{2, 4}) {
                assertEquals("POST", requests.get(i).method());
                assertEquals("{}", requests.get(i).body());
            }
            assertEquals("Bearer test-org-token", requests.get(5).authorization());
            for (int i : new int[]{3, 6, 7}) {
                assertEquals("Bearer test-repo-token", requests.get(i).authorization());
                assertEquals("application/vnd.github+json", requests.get(i).accept());
            }
            assertEquals("POST", requests.get(6).method());
            assertEquals("{\"content\":\"+1\"}", requests.get(6).body());
        }
    }

    @Test
    void acceptsGithubPkcs1Pem() throws Exception {
        var keyFile = writePem("pkcs1.pem", "RSA PRIVATE KEY", pkcs1(keys.getPrivate().getEncoded()));
        setMode(keyFile, "r--------");
        try (var mock = new Mock(); var api = new GithubApi(APP_ID, keyFile, Clock.fixed(NOW, ZoneOffset.UTC), mock.origin)) {
            mock.add(200, "{\"id\":7}");
            assertEquals(7, api.repositoryInstallation("acme/demo"));
            assertJwt(mock.requests.getFirst().authorization());
        }
    }

    @Test
    void rejectsUntrustedKeyPathsAndModesWithoutDisclosingPath() throws Exception {
        try (var mock = new Mock()) {
            Path symlink = Files.createSymbolicLink(dir.resolve("alias.pem"), pem);
            assertBadKey(mock, symlink);
            assertBadKey(mock, dir.resolve("../" + dir.getFileName() + "/app.pem"));
            assertBadKey(mock, Path.of("app.pem"));
            Path hardlink = Files.createLink(dir.resolve("duplicate.pem"), pem);
            assertBadKey(mock, pem);
            Files.delete(hardlink);
            setMode(pem, "rw-r-----");
            assertBadKey(mock, pem);
            setMode(pem, "rw-------");
            Path writable = Files.createDirectory(dir.resolve("writable"));
            setMode(writable, "rwxrwxrwx");
            var moved = Files.move(pem, writable.resolve("app.pem"));
            assertBadKey(mock, moved);
            Files.writeString(moved, "fake-key-data");
            setMode(writable, "rwx------");
            assertBadKey(mock, moved);
            assertTrue(mock.requests.isEmpty());
        }
    }

    @Test
    void refreshesBeforeExpiryAndAfterUnauthorizedWithoutReplay() throws Exception {
        var clock = new TestClock();
        try (var mock = new Mock(); var api = new GithubApi(APP_ID, pem, clock, mock.origin)) {
            mock.token("test-old-token", NOW.plusSeconds(120));
            mock.add(200, "[]");
            mock.add(200, "[]");
            mock.token("test-fresh-token", NOW.plusSeconds(480));
            mock.add(401, "{\"message\":\"synthetic-private-diagnostic\"}");
            mock.token("test-replacement-token", NOW.plusSeconds(480));
            mock.add(200, "[]");

            api.get(11, ISSUES);
            clock.now = NOW.plusSeconds(59);
            api.get(11, ISSUES);
            clock.now = NOW.plusSeconds(60);
            var error = assertThrows(GithubApi.ApiException.class, () -> api.react(11, ISSUES + "/1/reactions", "eyes"));
            assertEquals(401, error.statusCode());
            assertFalse(error.toString().contains("synthetic-private-diagnostic"));
            assertEquals(5, mock.requests.size());
            api.get(11, ISSUES);
            assertEquals("Bearer test-old-token", mock.requests.get(2).authorization());
            assertEquals("Bearer test-fresh-token", mock.requests.get(4).authorization());
            assertEquals("Bearer test-replacement-token", mock.requests.get(6).authorization());
        }
    }

    @Test
    void rejectsExpiredOrMalformedTokensBeforeUse() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.token("test-expired-token", NOW);
            mock.token("test token with spaces", NOW.plusSeconds(3600));
            mock.add(201, "{\"token\":123,\"expires_at\":\"2025-01-01T01:00:00Z\"}");
            for (int i = 0; i < 3; i++) {
                assertThrows(IOException.class, () -> api.get(11, ISSUES));
            }
            var tokenPath = "/app/installations/11/access_tokens";
            assertEquals(List.of(tokenPath, tokenPath, tokenPath), mock.requests.stream().map(Request::path).toList());
        }
    }

    @Test
    void followsOnlyNextAndReturnsAllItemsInOrder() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.token();
            String next = "<" + mock.origin + ISSUES + "?per_page=2&page=2>; rel=\"next\"";
            String last = "<" + ISSUES + "?page=2>; rel=\"last\"";
            mock.add(200, "[{\"id\":1},{\"id\":2}]", Map.of("Link", next + ", " + last));
            mock.add(200, "[{\"id\":3}]", Map.of("Link", "<" + ISSUES + "?per_page=2&page=1>; rel=\"prev\""));
            var result = api.pages(11, ISSUES + "?per_page=2");
            assertEquals(List.of(1L, 2L, 3L), result.stream().map(item -> item.path("id").longValue()).toList());
            assertEquals(3, mock.requests.size());
            assertEquals(ISSUES + "?per_page=2&page=2", mock.requests.getLast().path());
            assertEquals("Bearer test-token", mock.requests.getLast().authorization());
        }
    }

    @Test
    void rejectsBadLinksAndNeverFollowsRedirects() throws Exception {
        try (var mock = new Mock(); var other = new Mock(); var api = api(mock)) {
            mock.token();
            String endpoint = mock.origin + ISSUES;
            String address = mock.origin.getRawAuthority() + ISSUES + "?page=2";
            var unsafe = List.of(other.origin + ISSUES + "?page=2", mock.origin + "/repos/other/demo/issues?page=2", // scope
                    endpoint + "?page=2#fragment", endpoint + "/../issues?page=2", // unexpected URI syntax
                    "https://" + address, "http://user@" + address, ISSUES);
            for (String target : unsafe) {
                mock.add(200, "[1]", Map.of("Link", "<" + target + ">; rel=\"next\""));
                assertThrows(IOException.class, () -> api.pages(11, ISSUES));
            }
            mock.add(200, "[1]", Map.of("Link", "<" + ISSUES + "?page=2>; rel=\"next\", " + "<" + ISSUES + "?page=3>; rel=\"next\""));
            assertThrows(IOException.class, () -> api.pages(11, ISSUES));
            mock.add(302, "{}", Map.of("Location", other.origin + ISSUES));
            assertEquals(302, assertThrows(GithubApi.ApiException.class, () -> api.get(11, ISSUES)).statusCode());
            assertTrue(other.requests.isEmpty());
            assertEquals(unsafe.size() + 3, mock.requests.size());
        }
    }

    @Test
    void rejectsInvalidInputWithoutMakingRequests() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            var paths = List.of("http://localhost/anything", "//host/path", "/repos/../issues", "/repos/%2f/issues", // path
                    ISSUES + "#fragment", ISSUES + "?q=%ZZ", "repos/acme/demo");
            for (String path : paths) {
                assertThrows(IOException.class, () -> api.get(11, path));
            }
            assertThrows(IOException.class, () -> api.get(0, ISSUES));
            assertThrows(IOException.class, () -> api.repositoryInstallation("acme/demo/extra"));
            assertThrows(IOException.class, () -> api.organizationInstallation("org?foo"));
            assertThrows(IOException.class, () -> api.react(11, ISSUES, "invalid"));
            assertTrue(mock.requests.isEmpty());
        }
    }

    @Test
    void boundsPagesAndRejectsNonArrayOrInvalidJson() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.token();
            for (int i = 2; i <= 21; i++) {
                mock.add(200, "[1]", Map.of("Link", "<" + ISSUES + "?page=" + i + ">; rel=\"next\""));
            }
            assertThrows(IOException.class, () -> api.pages(11, ISSUES));
            assertEquals(21, mock.requests.size());
            mock.add(200, "{\"items\":[]}");
            assertThrows(IOException.class, () -> api.pages(11, ISSUES));
            mock.add(200, "{\"private-text\":1} {} ");
            var error = assertThrows(IOException.class, () -> api.get(11, ISSUES));
            assertFalse(error.toString().contains("private-text"));
            assertNull(error.getCause());
        }
    }

    @Test
    void boundsResponseBody() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.token();
            mock.add(200, "[" + " ".repeat(4 * 1024 * 1024) + "]");
            assertThrows(IOException.class, () -> api.get(11, ISSUES));
        }
    }

    @Test
    @Timeout(18)
    void bodyMustFinishByDeadlineEvenAfterHeadersArrive() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.token();
            mock.add(200, "[]", Map.of(), true);
            assertThrows(HttpTimeoutException.class, () -> api.get(11, ISSUES));
            assertEquals(0, mock.partialBody.getCount());
        }
    }

    @Test
    void returnsRateLimitMetadataWithoutRetryingOrReturningPartialPages() throws Exception {
        try (var mock = new Mock(); var api = api(mock)) {
            mock.token();
            mock.add(200, "[{\"id\":1}]", Map.of("Link", "<" + ISSUES + "?page=2>; rel=\"next\""));
            mock.add(403, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "1735689690", "Retry-After", "25"));
            var primary = assertThrows(GithubApi.ApiException.class, () -> api.pages(11, ISSUES));
            assertEquals(403, primary.statusCode());
            assertTrue(primary.rateLimited());
            assertEquals(Optional.of(NOW.plusSeconds(90)), primary.retryAt());
            assertEquals(3, mock.requests.size());

            mock.add(429, "{\"message\":\"synthetic private data\"}", Map.of("Retry-After", "Wed, 01 Jan 2025 00:01:30 GMT"));
            assertRateLimit(api, 429, 90);
            mock.add(429, "{}", Map.of("Retry-After", "42"));
            assertRateLimit(api, 429, 42);
            mock.add(403, "{\"message\":\"You have exceeded a secondary rate limit\"}");
            assertRateLimit(api, 403, 60);
            mock.add(503, "{}", Map.of("Retry-After", "35"));
            var unavailable = assertThrows(GithubApi.ApiException.class, () -> api.get(11, ISSUES));
            assertFalse(unavailable.rateLimited());
            assertEquals(Optional.of(NOW.plusSeconds(35)), unavailable.retryAt());
            mock.add(403, "{\"message\":\"Resource not accessible by integration\"}");
            var forbidden = assertThrows(GithubApi.ApiException.class, () -> api.get(11, ISSUES));
            assertFalse(forbidden.rateLimited());
            assertTrue(forbidden.retryAt().isEmpty());
            assertEquals(8, mock.requests.size());
        }
    }

    private static void assertRateLimit(GithubApi api, int status, int retrySeconds) {
        var error = assertThrows(GithubApi.ApiException.class, () -> api.get(11, ISSUES));
        assertEquals(status, error.statusCode());
        assertTrue(error.rateLimited());
        assertEquals(Optional.of(NOW.plusSeconds(retrySeconds)), error.retryAt());
        assertFalse(error.toString().contains("synthetic private data"));
    }

    private GithubApi api(Mock mock) throws IOException {
        return new GithubApi(APP_ID, pem, Clock.fixed(NOW, ZoneOffset.UTC), mock.origin);
    }

    private static void assertBadKey(Mock mock, Path candidate) {
        var error = assertThrows(IOException.class, () -> new GithubApi(APP_ID, candidate, Clock.systemUTC(), mock.origin));
        assertFalse(error.toString().contains(candidate.toString()));
        assertNull(error.getCause());
    }

    private Path writePem(String filename, String type, byte[] der) throws IOException {
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        var path = Files.createFile(dir.resolve(filename), mode);
        return Files.writeString(path, encodePem(type, der));
    }

    static String encodePem(String type, byte[] der) {
        var b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + b64 + "\n-----END " + type + "-----\n";
    }

    private static void setMode(Path path, String mode) throws IOException {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
    }

    private static byte[] pkcs1(byte[] pkcs8) {
        var der = ByteBuffer.wrap(pkcs8);
        readLength(der, 0x30);
        for (int tag : new int[]{2, 0x30}) {
            int length = readLength(der, tag);
            der.position(der.position() + length);
        }
        var key = new byte[readLength(der, 4)];
        der.get(key);
        return key;
    }

    private static int readLength(ByteBuffer der, int tag) {
        assertEquals(tag, Byte.toUnsignedInt(der.get()));
        int length = Byte.toUnsignedInt(der.get());
        if (length < 128) {
            return length;
        }
        int count = length & 127;
        length = 0;
        while (count-- > 0) {
            length = (length << 8) | Byte.toUnsignedInt(der.get());
        }
        return length;
    }

    private static void assertJwt(String authorization) throws Exception {
        assertTrue(authorization.startsWith("Bearer "));
        var parts = authorization.substring(7).split("\\.", -1);
        assertEquals(3, parts.length);
        var decoder = Base64.getUrlDecoder();
        assertEquals("RS256", JSON.readTree(decoder.decode(parts[0])).path("alg").stringValue());
        JsonNode claims = JSON.readTree(decoder.decode(parts[1]));
        assertEquals(Long.toString(APP_ID), claims.path("iss").stringValue());
        assertEquals(NOW.minusSeconds(60).getEpochSecond(), claims.path("iat").longValue());
        assertEquals(NOW.plusSeconds(540).getEpochSecond(), claims.path("exp").longValue());
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(keys.getPublic());
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(signature.verify(decoder.decode(parts[2])));
    }

    private static final class TestClock extends Clock {
        private Instant now = NOW;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private record Request(String method, String path, String authorization, String accept, String body) {
    }

    private record Reply(int status, String body, Map<String, String> headers, boolean stall) {
    }

    private static final class Mock implements AutoCloseable {
        private final HttpServer server;
        private final URI origin;
        private final List<Request> requests = new CopyOnWriteArrayList<>();
        private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
        private final CountDownLatch partialBody = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private Mock() throws IOException {
            var loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
            origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            server.createContext("/", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    requests.add(new Request(exchange.getRequestMethod(), exchange
                            .getRequestURI()
                            .toString(), headers.getFirst("Authorization"), headers.getFirst("Accept"), new String(exchange
                            .getRequestBody()
                            .readAllBytes(), StandardCharsets.UTF_8)));
                    var reply = replies.poll();
                    if (reply == null) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                    reply.headers().forEach(exchange.getResponseHeaders()::set);
                    byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(reply.status(), reply.stall() ? 0 : body.length);
                    exchange.getResponseBody().write(body);
                    if (reply.stall()) {
                        exchange.getResponseBody().flush();
                        partialBody.countDown();
                        release.await(20, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
        }

        private void add(int status, String body) {
            add(status, body, Map.of());
        }

        private void add(int status, String body, Map<String, String> headers) {
            add(status, body, headers, false);
        }

        private void add(int status, String body, Map<String, String> headers, boolean stall) {
            replies.add(new Reply(status, body, headers, stall));
        }

        private void token() {
            token("test-token", NOW.plusSeconds(3600));
        }

        private void token(String token, Instant expiry) {
            add(201, JSON.createObjectNode().put("token", token).put("expires_at", expiry.toString()).toString());
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
        }
    }
}
