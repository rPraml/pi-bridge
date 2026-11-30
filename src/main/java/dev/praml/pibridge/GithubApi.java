package dev.praml.pibridge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Trusted-service transport only. Installation grants and allowed repositories are provisioned outside this class.
 */
final class GithubApi implements AutoCloseable {
    private static final URI GITHUB = URI.create("https://api.github.com");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration LIST_TIMEOUT = Duration.ofSeconds(30);
    private static final int BODY_LIMIT = 4 * 1024 * 1024;
    private static final int LIST_BODY_LIMIT = 16 * 1024 * 1024;
    private static final int PAGE_LIMIT = 20;
    private static final int TOKEN_LIMIT = 256;
    private static final int PEM_LIMIT = 16 * 1024;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._~-]+");
    private static final Pattern LINK = Pattern.compile("\\s*<([^<>\\s]+)>\\s*;\\s*rel=\"([A-Za-z0-9_-]+)\"\\s*");
    private static final String PEM_HEADER = "-----BEGIN (RSA PRIVATE KEY|PRIVATE KEY)-----";
    private static final Pattern PEM = Pattern.compile(PEM_HEADER + "\\R([A-Za-z0-9+/=\\r\\n]+)\\R-----END \\1-----");
    private static final Pattern BEARER = Pattern.compile("[A-Za-z0-9._~+/-]{1,2048}=*");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,19}");
    private static final Set<String> REACTIONS = Set.of("+1", "-1", "laugh", "confused", "heart", "hooray", "rocket", "eyes");
    private static final byte[] RSA_ALGORITHM = HexFormat.of().parseHex("300d06092a864886f70d0101010500");
    private static final JsonMapper JSON = JsonMapper
            .builder(JsonFactory.builder().streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private static final HttpResponse.BodyHandler<byte[]> BOUNDED_BODY = ignored -> boundedBody();

    private final long appId;
    private final PrivateKey key;
    private final Clock clock;
    private final URI origin;
    private final HttpClient client;
    private final ScopedValue<Long> scopeDeadline = ScopedValue.newInstance();
    private final LinkedHashMap<Long, Token> tokens = new LinkedHashMap<>(16, 0.75f, true);

    GithubApi(long appId, Path privateKey, Clock clock) throws IOException {
        this(appId, privateKey, clock, GITHUB);
    }

    // The alternate origin is for mock HTTP tests, never service configuration.
    GithubApi(long appId, Path privateKey, Clock clock, URI origin) throws IOException {
        boolean webScheme = "https".equalsIgnoreCase(origin.getScheme()) || "http".equalsIgnoreCase(origin.getScheme());
        boolean bareOrigin = "".equals(origin.getRawPath()) && origin.getRawQuery() == null && origin.getRawFragment() == null;
        if (appId <= 0 || origin.getHost() == null || origin.getRawUserInfo() != null || !bareOrigin || !webScheme) {
            throw new IllegalArgumentException("invalid GitHub App ID or API origin");
        }
        this.appId = appId;
        this.key = readKey(privateKey);
        this.clock = clock;
        this.origin = origin;
        this.client = HttpClient
                .newBuilder()
                .connectTimeout(REQUEST_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build();
    }

    @FunctionalInterface
    interface Operation<T extends @Nullable Object> {
        T run() throws IOException, InterruptedException, SQLException, TaskQueue.Refusal;
    }

    <T extends @Nullable Object> T within(Duration limit,
            Operation<T> operation) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        long end = Math.min(deadline(limit), scopeDeadline.orElse(Long.MAX_VALUE));
        try {
            return ScopedValue.where(scopeDeadline, end).call(operation::run);
        } catch (IOException | InterruptedException | SQLException | TaskQueue.Refusal | RuntimeException e) {
            throw e;
        } catch (Exception impossible) {
            throw new AssertionError(impossible);
        }
    }

    void checkBudget() throws IOException {
        if (scopeDeadline.isBound() && scopeDeadline.get() - System.nanoTime() <= 0) {
            throw new HttpTimeoutException("GitHub scan deadline exceeded");
        }
    }

    long repositoryInstallation(String slug) throws IOException, InterruptedException {
        String[] parts = slug.split("/", -1);
        if (parts.length != 2 || !validName(parts[0]) || !validName(parts[1])) {
            throw new IOException("invalid GitHub repository slug");
        }
        return installation("/repos/" + slug + "/installation");
    }

    long organizationInstallation(String org) throws IOException, InterruptedException {
        if (!validName(org)) {
            throw new IOException("invalid GitHub organization name");
        }
        return installation("/orgs/" + org + "/installation");
    }

    JsonNode get(long installation, String path) throws IOException, InterruptedException {
        return json(authenticated(installation, endpoint(path), null, deadline(REQUEST_TIMEOUT), 200).body());
    }

    List<JsonNode> pages(long installation, String path) throws IOException, InterruptedException {
        return pages(installation, path, null);
    }

    // GitHub sometimes emits a stable numeric repository/team route in Link headers for a named route.
    List<JsonNode> pages(long installation, String path, @Nullable String trustedAlias) throws IOException, InterruptedException {
        URI first = endpoint(path);
        URI page = first;
        long deadline = deadline(LIST_TIMEOUT);
        var visited = new HashSet<URI>();
        var result = new ArrayList<JsonNode>();
        int bytes = 0;
        for (int count = 0; count < PAGE_LIMIT; count++) {
            if (!visited.add(page)) {
                throw new IOException("GitHub pagination loop");
            }
            var response = authenticated(installation, page, null, deadline, 200);
            bytes += response.body().length;
            if (bytes > LIST_BODY_LIMIT) {
                throw new IOException("GitHub listing exceeds byte limit");
            }
            var items = json(response.body());
            if (!items.isArray()) {
                throw new IOException("GitHub listing is not an array");
            }
            items.forEach(result::add);
            var next = nextPage(response.headers(), first, trustedAlias);
            if (next == null) {
                return List.copyOf(result);
            }
            page = next;
        }
        throw new IOException("GitHub pagination exceeds page limit");
    }

    void react(long installation, String path, String content) throws IOException, InterruptedException {
        if (!REACTIONS.contains(content)) {
            throw new IOException("invalid GitHub reaction");
        }
        authenticated(installation, endpoint(path), JSON
                .createObjectNode()
                .put("content", content)
                .toString(), deadline(REQUEST_TIMEOUT), 200, 201);
    }

    Instant serverTime(long installation, String path) throws IOException, InterruptedException {
        var dates = authenticated(installation, endpoint(path), null, deadline(REQUEST_TIMEOUT), 200).headers().allValues("Date");
        if (dates.size() == 1) {
            var date = httpDate(dates.getFirst());
            if (date != null) {
                return date;
            }
        }
        throw new IOException("GitHub response lacks a valid Date header");
    }

    @Override
    public void close() {
        client.shutdownNow();
        synchronized (tokens) {
            tokens.clear();
        }
    }

    private long installation(String path) throws IOException, InterruptedException {
        var id = json(send(endpoint(path), jwt(), null, deadline(REQUEST_TIMEOUT), 200).body()).path("id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            throw new IOException("invalid GitHub installation response");
        }
        return id.longValue();
    }

    private HttpResponse<byte[]> authenticated(long installation,
            URI uri,
            @Nullable String body,
            long deadline,
            int... expected) throws IOException, InterruptedException {
        var token = token(installation, deadline);
        try {
            return send(uri, token.value, body, deadline, expected);
        } catch (ApiException e) {
            if (e.statusCode() == 401) {
                synchronized (tokens) {
                    if (tokens.get(installation) == token) {
                        tokens.remove(installation);
                    }
                }
            }
            throw e; // Never replay a request here, especially a write.
        }
    }

    private Token token(long installation, long deadline) throws IOException, InterruptedException {
        if (installation <= 0) {
            throw new IOException("invalid GitHub installation ID");
        }
        synchronized (tokens) {
            var cached = tokens.get(installation);
            if (cached != null && cached.expiresAt.isAfter(clock.instant().plusSeconds(60))) {
                return cached;
            }
            tokens.remove(installation);
        }
        // Do not hold a monitor during network I/O. Concurrent cache misses may mint independent tokens.
        var uri = endpoint("/app/installations/" + installation + "/access_tokens");
        var response = json(send(uri, jwt(), "{}", deadline, 201).body());
        var value = response.path("token").stringValue("");
        var expiry = response.path("expires_at").stringValue("");
        Instant expiresAt;
        try {
            expiresAt = Instant.parse(expiry);
        } catch (DateTimeException e) {
            throw new IOException("invalid GitHub installation token response");
        }
        var now = clock.instant();
        if (value.length() > 2048 || !BEARER.matcher(value).matches() || !expiresAt.isAfter(now)) {
            throw new IOException("invalid GitHub installation token response");
        }
        var cap = now.plus(Duration.ofHours(1));
        var token = new Token(value, expiresAt.isBefore(cap) ? expiresAt : cap);
        synchronized (tokens) {
            tokens.put(installation, token);
            if (tokens.size() > TOKEN_LIMIT) {
                tokens.pollFirstEntry();
            }
        }
        return token;
    }

    private String jwt() throws IOException {
        var now = clock.instant();
        var claims = JSON
                .createObjectNode()
                .put("iat", now.minusSeconds(60).getEpochSecond())
                .put("exp", now.plusSeconds(540).getEpochSecond())
                .put("iss", Long.toString(appId));
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.US_ASCII));
        String payload = header + "." + encoder.encodeToString(claims.toString().getBytes(StandardCharsets.US_ASCII));
        try {
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            signature.update(payload.getBytes(StandardCharsets.US_ASCII));
            return payload + "." + encoder.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IOException("could not sign GitHub App JWT");
        }
    }

    private HttpResponse<byte[]> send(URI uri,
            String bearer,
            @Nullable String body,
            long operationDeadline,
            int... expected) throws IOException, InterruptedException {
        long end = Math.min(operationDeadline, scopeDeadline.orElse(Long.MAX_VALUE));
        long deadline = Math.min(end - System.nanoTime(), REQUEST_TIMEOUT.toNanos());
        if (deadline <= 0) {
            throw new HttpTimeoutException("GitHub API deadline exceeded");
        }
        var request = HttpRequest
                .newBuilder(uri)
                .timeout(Duration.ofNanos(deadline))
                .header("Authorization", "Bearer " + bearer)
                .header("Accept", "application/vnd.github+json")
                .header("Cache-Control", "no-cache")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "pi-bridge");
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        long started = System.nanoTime();
        var future = client.sendAsync(request.build(), BOUNDED_BODY);
        HttpResponse<byte[]> response;
        try {
            // Bound the complete body, including a peer that sends headers and then stalls.
            response = future.get(deadline - (System.nanoTime() - started), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new HttpTimeoutException("GitHub API deadline exceeded");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof HttpTimeoutException) {
                throw new HttpTimeoutException("GitHub API deadline exceeded");
            }
            throw new IOException("GitHub API transport failed or response exceeded size limit");
        }
        for (int status : expected) {
            if (response.statusCode() == status) {
                return response;
            }
        }
        throw apiFailure(response);
    }

    private static HttpResponse.BodySubscriber<byte[]> boundedBody() {
        var bytes = HttpResponse.BodySubscribers.ofByteArray();
        return HttpResponse.BodySubscribers.limiting(bytes, BODY_LIMIT);
    }

    private ApiException apiFailure(HttpResponse<byte[]> response) {
        var headers = response.headers();
        var retry = headers.firstValue("Retry-After");
        boolean exhausted = headers.firstValue("X-RateLimit-Remaining").filter("0"::equals).isPresent();
        int status = response.statusCode();
        boolean limited = status == 429 || (status == 403 && (exhausted || retry.isPresent() || rateMessage(response.body())));
        Instant now = clock.instant();
        Instant retryAt = retry.map(value -> retryAfter(value, now)).orElse(null);
        if (limited && exhausted) {
            var reset = headers.firstValue("X-RateLimit-Reset").map(GithubApi::epochSecond).orElse(null);
            if (reset != null && reset.isAfter(now) && (retryAt == null || reset.isAfter(retryAt))) {
                retryAt = reset;
            }
        }
        if (limited && (retryAt == null || !retryAt.isAfter(now))) {
            retryAt = now.plusSeconds(60);
        }
        return new ApiException(status, limited, retryAt);
    }

    private static boolean rateMessage(byte[] body) {
        try {
            return json(body).path("message").stringValue("").toLowerCase(Locale.ROOT).contains("rate limit");
        } catch (IOException e) {
            return false;
        }
    }

    private static @Nullable Instant retryAfter(String value, Instant now) {
        if (!DIGITS.matcher(value).matches()) {
            return httpDate(value);
        }
        try {
            return now.plusSeconds(Long.parseLong(value));
        } catch (DateTimeException | ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static @Nullable Instant epochSecond(String value) {
        if (DIGITS.matcher(value).matches()) {
            try {
                return Instant.ofEpochSecond(Long.parseLong(value));
            } catch (DateTimeException | NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static @Nullable Instant httpDate(String value) {
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeException e) {
            return null;
        }
    }

    private static JsonNode json(byte[] body) throws IOException {
        try {
            var node = JSON.readTree(body);
            if (node != null && !node.isMissingNode()) {
                return node;
            }
        } catch (JacksonException e) {
            // Parser messages can include response data.
        }
        throw new IOException("invalid GitHub JSON response");
    }

    private static long deadline(Duration timeout) {
        return System.nanoTime() + timeout.toNanos();
    }

    private static boolean validName(String value) {
        return NAME.matcher(value).matches() && !value.equals(".") && !value.equals("..");
    }

    private URI endpoint(String path) throws IOException {
        var uri = parseUri(path);
        boolean rooted = path.startsWith("/") && !path.startsWith("//");
        boolean relative = uri.getRawAuthority() == null && !uri.isAbsolute() && uri.getRawFragment() == null;
        if (path.length() > 4096 || !rooted || !relative) {
            throw new IOException("invalid GitHub API path");
        }
        for (String segment : uri.getRawPath().substring(1).split("/", -1)) {
            if (!validName(segment)) {
                throw new IOException("invalid GitHub API path");
            }
        }
        return origin.resolve(uri);
    }

    private @Nullable URI nextPage(HttpHeaders headers, URI first, @Nullable String trustedAlias) throws IOException {
        URI next = null;
        for (String line : headers.allValues("Link")) {
            var matcher = LINK.matcher(line);
            int start = 0;
            while (true) {
                if (!matcher.region(start, line.length()).lookingAt()) {
                    throw new IOException("invalid GitHub pagination Link");
                }
                if (matcher.group(2).equalsIgnoreCase("next")) {
                    if (next != null) {
                        throw new IOException("ambiguous GitHub next page");
                    }
                    var link = parseUri(matcher.group(1));
                    // GitHub normally provides absolute URLs. Resolve rooted links against the original origin.
                    var target = origin.resolve(link);
                    boolean sameHost = origin.getHost().equalsIgnoreCase(target.getHost()) && port(origin) == port(target);
                    boolean sameScheme = origin.getScheme().equalsIgnoreCase(target.getScheme());
                    boolean scoped = first.getRawPath().equals(link.getRawPath()) || Objects.equals(trustedAlias, link.getRawPath());
                    boolean bare = target.getRawUserInfo() == null && target.getRawFragment() == null;
                    if (!sameHost || !sameScheme || !scoped || !bare || target.toString().length() > 4096) {
                        throw new IOException("unsafe GitHub next page");
                    }
                    // Reconstruct from the trusted origin so equivalent spellings cannot evade loop detection.
                    next = endpoint(first.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery()));
                }
                start = matcher.end();
                if (start == line.length()) {
                    break;
                }
                if (line.charAt(start++) != ',') {
                    throw new IOException("invalid GitHub pagination Link");
                }
            }
        }
        return next;
    }

    private static URI parseUri(String value) throws IOException {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid GitHub API URI");
        }
    }

    private static int port(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static boolean trustedDirectory(int mode) {
        return (mode & 0170000) == 0040000 && ((mode & 0022) == 0 || (mode & 01000) != 0);
    }

    private static PrivateKey readKey(Path path) throws IOException {
        byte[] pem = null;
        byte[] der = null;
        byte[] pkcs8 = null;
        try {
            // Linux: require bridge ownership and a stable canonical path through trusted directories.
            var uid = Files.getAttribute(Path.of("/proc/self"), "unix:uid");
            if (!path.isAbsolute() || !path.equals(path.toRealPath())) {
                throw new IOException();
            }
            for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
                var attrs = Files.readAttributes(parent, "unix:mode,uid", LinkOption.NOFOLLOW_LINKS);
                boolean trustedOwner = uid.equals(attrs.get("uid")) || Integer.valueOf(0).equals(attrs.get("uid"));
                if (!(attrs.get("mode") instanceof Integer mode) || !trustedOwner || !trustedDirectory(mode)) {
                    throw new IOException();
                }
            }
            var attrs = Files.readAttributes(path, "unix:mode,uid,nlink", LinkOption.NOFOLLOW_LINKS);
            boolean privateOwner = uid.equals(attrs.get("uid")) && Integer.valueOf(1).equals(attrs.get("nlink"));
            if (!(attrs.get("mode") instanceof Integer mode) || (mode != 0100400 && mode != 0100600) || !privateOwner) {
                throw new IOException();
            }
            try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                pem = in.readNBytes(PEM_LIMIT + 1);
            }
            if (pem.length > PEM_LIMIT) {
                throw new IOException();
            }
            var match = PEM.matcher(new String(pem, StandardCharsets.US_ASCII).strip());
            if (!match.matches()) {
                throw new IOException();
            }
            der = Base64.getDecoder().decode(match.group(2).replace("\r", "").replace("\n", ""));
            pkcs8 = match.group(1).equals("RSA PRIVATE KEY") ? wrapPkcs1(der) : der;
            var key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            if (key instanceof RSAPrivateKey rsa && rsa.getModulus().bitLength() >= 2048) {
                return rsa;
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException | SecurityException | UnsupportedOperationException e) {
            // Never disclose the private key path, contents, or provider diagnostics.
        } finally {
            if (pem != null) {
                Arrays.fill(pem, (byte) 0);
            }
            if (der != null) {
                Arrays.fill(der, (byte) 0);
            }
            if (pkcs8 != null) {
                Arrays.fill(pkcs8, (byte) 0);
            }
        }
        throw new IOException("invalid GitHub App private key; require an owned canonical 0400 or 0600 RSA PEM in trusted directories");
    }

    // PKCS#8 PrivateKeyInfo: SEQUENCE { version INTEGER 0, rsaEncryption AlgorithmIdentifier, privateKey OCTET STRING }.
    private static byte[] wrapPkcs1(byte[] der) {
        int length = 3 + RSA_ALGORITHM.length + 1 + lengthBytes(der.length) + der.length;
        var wrapped = ByteBuffer.allocate(1 + lengthBytes(length) + length);
        wrapped.put((byte) 0x30);
        putLength(wrapped, length);
        wrapped.put((byte) 2).put((byte) 1).put((byte) 0).put(RSA_ALGORITHM).put((byte) 4);
        putLength(wrapped, der.length);
        return wrapped.put(der).array();
    }

    private static int lengthBytes(int length) {
        return length < 128 ? 1 : length < 256 ? 2 : 3;
    }

    private static void putLength(ByteBuffer out, int length) {
        if (length < 128) {
            out.put((byte) length);
        } else if (length < 256) {
            out.put((byte) 0x81).put((byte) length);
        } else {
            out.put((byte) 0x82).putShort((short) length);
        }
    }

    private static final class Token {
        private final String value;
        private final Instant expiresAt;

        private Token(String value, Instant expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }

    static final class ApiException extends IOException {
        private static final long serialVersionUID = 1L;
        private final int statusCode;
        private final boolean rateLimited;
        private final @Nullable Instant retryAt;

        private ApiException(int statusCode, boolean rateLimited, @Nullable Instant retryAt) {
            super("GitHub API returned HTTP " + statusCode);
            this.statusCode = statusCode;
            this.rateLimited = rateLimited;
            this.retryAt = retryAt;
        }

        int statusCode() {
            return statusCode;
        }

        boolean rateLimited() {
            return rateLimited;
        }

        Optional<Instant> retryAt() {
            return Optional.ofNullable(retryAt);
        }
    }
}
