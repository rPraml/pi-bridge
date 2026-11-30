package dev.praml.pibridge;

import java.io.IOException;
import java.io.Serial;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Host-only GitHub REST transport using the logged-in gh CLI.
 */
final class GithubApi {
    private static final String HOST = "github.com";
    private static final URI ORIGIN = URI.create("https://api.github.com");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration LIST_TIMEOUT = Duration.ofSeconds(30);
    private static final int BODY_LIMIT = 4 * 1024 * 1024;
    private static final int HEADER_LIMIT = 32 * 1024;
    private static final int LIST_BODY_LIMIT = 16 * 1024 * 1024;
    private static final int PAGE_LIMIT = 20;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._~-]+");
    private static final Pattern LINK = Pattern.compile("\\s*<([^<>\\s]+)>\\s*;\\s*rel=\"([A-Za-z0-9_-]+)\"\\s*");
    private static final Pattern HTTP = Pattern.compile("HTTP/[12](?:\\.[01])? ([1-5][0-9]{2})(?: [^\\r\\n]*)?");
    private static final Pattern HEADER_END = Pattern.compile("\\r?\\n\\r?\\n");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,19}");
    private static final Set<String> STATUS_REACTIONS = Set.of("confused", "hooray", "rocket", "eyes");
    private static final JsonMapper JSON = JsonMapper
            .builder(JsonFactory.builder().streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private final ScopedValue<Long> scopeDeadline = ScopedValue.newInstance();
    private final Path executable;
    private final Path home;
    private final Clock clock;
    private final Map<String, String> session;

    static GithubApi configure(Map<String, String> env, Clock clock) throws IOException {
        var executable = Path.of(env.getOrDefault("PI_BRIDGE_GH", "/usr/bin/gh"));
        var home = Path.of(System.getProperty("user.home"));
        var session = new HashMap<String, String>();
        // Retain only the session bus information needed by the host login's credential store.
        for (String name : List.of("DBUS_SESSION_BUS_ADDRESS", "XDG_RUNTIME_DIR")) {
            String value = env.get(name);
            if (value != null) {
                session.put(name, value);
            }
        }
        return new GithubApi(executable, home, clock, session);
    }

    GithubApi(Path executable, Path home, Clock clock, Map<String, String> session) throws IOException {
        if (!executable.isAbsolute() || !home.isAbsolute()) {
            throw new IllegalArgumentException();
        }
        this.executable = executable.toRealPath();
        if (!Files.isRegularFile(this.executable) || !Files.isExecutable(this.executable) || !Files.isDirectory(home)) {
            throw new IOException("gh executable or account home is unavailable");
        }
        this.home = home;
        this.clock = clock;
        this.session = Map.copyOf(session);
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

    JsonNode get(String path) throws IOException, InterruptedException {
        return json(send(endpoint(path), null, deadline(REQUEST_TIMEOUT), 200).body);
    }

    List<JsonNode> pages(String path, @Nullable String trustedAlias) throws IOException, InterruptedException {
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
            var response = send(page, null, deadline, 200);
            bytes += response.body.length;
            if (bytes > LIST_BODY_LIMIT) {
                throw new IOException("GitHub listing exceeds byte limit");
            }
            var items = json(response.body);
            if (!items.isArray()) {
                throw new IOException("GitHub listing is not an array");
            }
            items.forEach(result::add);
            var next = nextPage(response.headers.getOrDefault("link", List.of()), first, trustedAlias);
            if (next == null) {
                return List.copyOf(result);
            }
            page = next;
        }
        throw new IOException("GitHub pagination exceeds page limit");
    }

    void react(String path, String content) throws IOException, InterruptedException {
        if (!STATUS_REACTIONS.contains(content)) {
            throw new IOException("invalid GitHub status reaction");
        }
        send(endpoint(path), content, deadline(REQUEST_TIMEOUT), 200, 201);
    }

    Instant serverTime(String path) throws IOException, InterruptedException {
        var dates = send(endpoint(path), null, deadline(REQUEST_TIMEOUT), 200).headers.getOrDefault("date", List.of());
        if (dates.size() == 1) {
            var date = httpDate(dates.getFirst());
            if (date != null) {
                return date;
            }
        }
        throw new IOException("GitHub response lacks a valid Date header");
    }

    JsonNode post(String path, JsonNode body) throws IOException, InterruptedException {
        return json(send(endpoint(path), null, JSON.writeValueAsBytes(body), deadline(REQUEST_TIMEOUT), 201).body);
    }

    void hostEnvironment(Map<String, String> env) {
        env.clear();
        env.putAll(session);
        env.put("HOME", home.toString());
        env.put("PATH", "/usr/bin:/bin");
        env.put("NO_COLOR", "1");
        env.put("GH_PROMPT_DISABLED", "1");
        env.put("GH_NO_UPDATE_NOTIFIER", "1");
    }

    Path executable() {
        return executable;
    }

    private ProcessBuilder command(URI endpoint, @Nullable String reaction, boolean jsonInput) {
        String method = reaction == null && !jsonInput ? "GET" : "POST";
        var args = new ArrayList<>(List.of(executable.toString(), "api", "--hostname", HOST, "--include", "--method", method));
        args.addAll(List.of("-H", "Accept: application/vnd.github+json"));
        args.addAll(List.of("-H", "X-GitHub-Api-Version: 2022-11-28", "-H", "Cache-Control: no-cache"));
        if (reaction != null) {
            args.addAll(List.of("-f", "content=" + reaction));
        }
        if (jsonInput) {
            args.addAll(List.of("--input", "-"));
        }
        args.addAll(List.of("--", endpoint.toString()));
        var builder = new ProcessBuilder(args).directory(Path.of("/").toFile());
        hostEnvironment(builder.environment());
        if (!jsonInput) {
            builder.redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()));
        }
        return builder.redirectError(ProcessBuilder.Redirect.DISCARD);
    }

    private Response send(URI endpoint,
            @Nullable String reaction,
            long operationDeadline,
            int... expected) throws IOException, InterruptedException {
        return send(endpoint, reaction, null, operationDeadline, expected);
    }

    private Response send(URI endpoint,
            @Nullable String reaction,
            byte @Nullable [] input,
            long operationDeadline,
            int... expected) throws IOException, InterruptedException {
        long end = Math.min(Math.min(operationDeadline, deadline(REQUEST_TIMEOUT)), scopeDeadline.orElse(Long.MAX_VALUE));
        remaining(end);
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        var process = command(endpoint, reaction, input != null).start();
        Thread writer = input == null ? null : Thread.ofVirtual().start(() -> {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input);
            } catch (IOException ignored) {
                // The HTTP response and gh exit status determine the operation's outcome.
            }
        });
        var output = new FutureTask<>(() -> process.getInputStream().readNBytes(HEADER_LIMIT + BODY_LIMIT + 1));
        var reader = Thread.ofVirtual().name("gh-api-output").start(output);
        try {
            if (!reader.join(Duration.ofNanos(remaining(end)))) {
                throw timeout();
            }
            if (output.state() != java.util.concurrent.Future.State.SUCCESS) {
                throw new IOException("gh response could not be read");
            }
            byte[] data = output.resultNow();
            if (data.length > HEADER_LIMIT + BODY_LIMIT) {
                throw new IOException("gh response exceeds size limit");
            }
            if (!process.waitFor(remaining(end), TimeUnit.NANOSECONDS)) {
                throw timeout();
            }
            var response = response(data);
            if (process.exitValue() == 0 && Arrays.stream(expected).anyMatch(status -> status == response.status)) {
                return response;
            }
            throw apiFailure(response);
        } finally {
            if (writer != null) {
                writer.interrupt();
            }
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    private static final class Response {
        private final int status;
        private final Map<String, List<String>> headers;
        private final byte[] body;

        private Response(int status, Map<String, List<String>> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        Optional<String> header(String name) {
            return headers.getOrDefault(name, List.of()).stream().findFirst();
        }
    }

    private static Response response(byte[] data) throws IOException {
        // gh --include prints a status line and headers before the raw body (mixed LF and CRLF).
        String prefix = new String(data, 0, Math.min(data.length, HEADER_LIMIT), StandardCharsets.ISO_8859_1);
        var separator = HEADER_END.matcher(prefix);
        if (!separator.find() || data.length - separator.end() > BODY_LIMIT) {
            throw new IOException("missing or oversized gh HTTP output; check the host gh login and CLI");
        }
        var lines = prefix.substring(0, separator.start()).split("\\r?\\n", -1);
        var status = HTTP.matcher(lines[0]);
        if (!status.matches()) {
            throw new IOException("invalid gh HTTP status line");
        }
        var headers = new HashMap<String, List<String>>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon < 1) {
                throw new IOException("invalid gh HTTP header");
            }
            String name = lines[i].substring(0, colon).toLowerCase(Locale.ROOT);
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(lines[i].substring(colon + 1).strip());
        }
        return new Response(Integer.parseInt(status.group(1)), headers, Arrays.copyOfRange(data, separator.end(), data.length));
    }

    private ApiException apiFailure(Response response) {
        var retry = response.header("retry-after");
        boolean exhausted = response.header("x-ratelimit-remaining").filter("0"::equals).isPresent();
        int status = response.status;
        boolean limited = status == 429 || (status == 403 && (exhausted || retry.isPresent() || rateMessage(response.body)));
        Instant now = clock.instant();
        Instant retryAt = retry.map(value -> retryAfter(value, now)).orElse(null);
        var reset = response.header("x-ratelimit-reset").map(GithubApi::epochSecond).orElse(null);
        if (limited && exhausted && reset != null && reset.isAfter(now) && (retryAt == null || reset.isAfter(retryAt))) {
            retryAt = reset;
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
        if (DIGITS.matcher(value).matches()) {
            try {
                return now.plusSeconds(Long.parseLong(value));
            } catch (ArithmeticException | DateTimeException | NumberFormatException e) {
                return null;
            }
        }
        return httpDate(value);
    }

    private static @Nullable Instant epochSecond(String value) {
        try {
            return Instant.ofEpochSecond(Long.parseLong(value));
        } catch (DateTimeException | NumberFormatException e) {
            return null;
        }
    }

    private static @Nullable Instant httpDate(String value) {
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeException e) {
            return null;
        }
    }

    private static long deadline(Duration timeout) {
        return System.nanoTime() + timeout.toNanos();
    }

    private static long remaining(long end) throws HttpTimeoutException {
        long left = end - System.nanoTime();
        if (left <= 0) {
            throw timeout();
        }
        return left;
    }

    private static HttpTimeoutException timeout() {
        return new HttpTimeoutException("gh API deadline exceeded");
    }

    private static URI endpoint(String path) throws IOException {
        var uri = parseUri(path);
        boolean rooted = path.startsWith("/") && !path.startsWith("//");
        boolean relative = uri.getRawAuthority() == null && !uri.isAbsolute() && uri.getRawFragment() == null;
        if (path.length() > 4096 || !rooted || !relative || path.contains("://")) {
            throw new IOException("invalid gh API path");
        }
        for (String segment : uri.getRawPath().substring(1).split("/", -1)) {
            if (!NAME.matcher(segment).matches() || segment.equals(".") || segment.equals("..")) {
                throw new IOException("invalid gh API path");
            }
        }
        return uri;
    }

    private static @Nullable URI nextPage(List<String> links, URI first, @Nullable String trustedAlias) throws IOException {
        URI next = null;
        for (String line : links) {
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
                    next = pageEndpoint(first, parseUri(matcher.group(1)), trustedAlias);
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

    private static URI pageEndpoint(URI first, URI link, @Nullable String trustedAlias) throws IOException {
        var target = ORIGIN.resolve(link);
        boolean host = ORIGIN.getHost().equalsIgnoreCase(target.getHost()) && (target.getPort() == -1 || target.getPort() == 443);
        boolean https = "https".equalsIgnoreCase(target.getScheme());
        boolean scoped = first.getRawPath().equals(link.getRawPath()) || Objects.equals(trustedAlias, link.getRawPath());
        boolean bare = target.getRawUserInfo() == null && target.getRawFragment() == null;
        if (!host || !https || !scoped || !bare || target.toString().length() > 4096) {
            throw new IOException("unsafe GitHub next page");
        }
        // Never pass an absolute Link target to gh (gh accepts arbitrary absolute URLs).
        return endpoint(first.getRawPath() + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery()));
    }

    private static URI parseUri(String value) throws IOException {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid GitHub API URI");
        }
    }

    private static JsonNode json(byte[] body) throws IOException {
        try {
            var value = JSON.readTree(body);
            if (value == null || value.isMissingNode()) {
                throw new IOException("empty GitHub response");
            }
            return value;
        } catch (JacksonException e) {
            throw new IOException("invalid GitHub JSON response");
        }
    }

    static final class ApiException extends IOException {
        @Serial
        private static final long serialVersionUID = 1L;

        private final int status;
        private final boolean rateLimited;
        private final @Nullable Instant retryAt;

        private ApiException(int status, boolean rateLimited, @Nullable Instant retryAt) {
            super("gh API request failed (HTTP " + status + ")");
            this.status = status;
            this.rateLimited = rateLimited;
            this.retryAt = retryAt;
        }

        int statusCode() {
            return status;
        }

        boolean rateLimited() {
            return rateLimited;
        }

        Optional<Instant> retryAt() {
            return Optional.ofNullable(retryAt);
        }
    }
}
