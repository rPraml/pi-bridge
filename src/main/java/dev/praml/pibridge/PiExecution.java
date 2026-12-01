package dev.praml.pibridge;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.RpcFailure.Kind.CANCELLED;
import static dev.praml.pibridge.RpcFailure.Kind.CLEANUP;
import static dev.praml.pibridge.RpcFailure.Kind.PROTOCOL;
import static dev.praml.pibridge.RpcFailure.Kind.RUN_FAILED;

/**
 * Shared one-shot execution for direct CLI calls and queue attempts.
 */
record PiExecution(Path executable, @Nullable Path agentDir, Duration timeout) {
    static PiExecution configure(String executable, Map<String, String> env, String seconds) throws IOException {
        Path pi = absoluteRealPath(executable);
        if (!Files.isRegularFile(pi) || !Files.isExecutable(pi)) {
            throw new IllegalArgumentException();
        }
        String configured = env.get("PI_BRIDGE_AGENT_DIR");
        Path agentDir = configured == null ? null : absoluteRealPath(configured);
        if (agentDir != null && !Files.isDirectory(agentDir)) {
            throw new IllegalArgumentException();
        }
        return new PiExecution(pi, agentDir, timeout(seconds));
    }

    static Duration timeout(String seconds) {
        int timeout = Integer.parseInt(seconds);
        if (timeout < 1 || timeout > 300) {
            throw new IllegalArgumentException();
        }
        return Duration.ofSeconds(timeout);
    }

    JsonNode run(@Nullable String message) throws IOException, RpcFailure {
        checkInterrupted();
        try (var scratch = new Scratch()) {
            Path home = Files.createDirectory(scratch.path.resolve("home"));
            Path work = Files.createDirectory(scratch.path.resolve("work"));
            Path config = agentDir == null ? Files.createDirectory(home.resolve("agent")) : agentDir;
            checkInterrupted();
            return exchange(processBuilder(work, home, config), timeout, message);
        }
    }

    static JsonNode exchange(ProcessBuilder builder, Duration timeout, @Nullable String message) throws RpcFailure {
        return exchange(builder, timeout, message, false);
    }

    record Session(String id, @Nullable String file, String model) {
        String check(PiRpc rpc) throws RpcFailure {
            var state = rpc.await(rpc.request(PiRpc.Command.STATE, null));
            String actual = state.path("sessionFile").stringValue("");
            boolean sameId = id.equals(state.path("sessionId").stringValue(null));
            boolean sameFile = file == null || file.equals(actual);
            boolean scoped = actual.matches("/dispatch-sessions/[A-Za-z0-9][A-Za-z0-9._-]{0,199}\\.jsonl");
            var selected = state.path("model");
            boolean expectedTransport = "openai-codex".equals(selected.path("provider").stringValue(null)) // pinned
                    && "openai-codex-responses".equals(selected.path("api").stringValue(null));
            boolean pinned = expectedTransport && model.equals(selected.path("id").stringValue(null)) // identity
                    && "low".equals(state.path("thinkingLevel").stringValue(null));
            boolean idle = !state.path("isStreaming").booleanValue(true) && !state.path("isCompacting").booleanValue(true) // idle
                    && state.path("pendingMessageCount").intValue(-1) == 0;
            if (!sameId || !sameFile || !scoped || !pinned || !idle) {
                throw new RpcFailure(PROTOCOL);
            }
            return actual;
        }
    }

    static JsonNode exchange(ProcessBuilder builder, Duration timeout, @Nullable String message, boolean dispatch) throws RpcFailure {
        return exchange(builder, timeout, message, dispatch, null);
    }

    static JsonNode exchange(ProcessBuilder builder,
            Duration timeout,
            @Nullable String message,
            boolean dispatch,
            @Nullable Session session) throws RpcFailure {
        checkInterrupted();
        try (var rpc = new PiRpc(builder, timeout)) {
            ObjectNode usage = dispatch ? JSON.createObjectNode() : null;
            String sessionFile = session == null ? null : session.check(rpc);
            try {
                checkInterrupted();
                ObjectNode result = message == null ? state(rpc) : prompt(rpc, message, usage);
                rpc.finish(dispatch ? Duration.ofSeconds(4) : Duration.ofSeconds(1));
                if (usage != null) {
                    result.set("codingRpc", diagnostics(rpc, usage));
                }
                return result;
            } catch (RpcFailure e) {
                if (usage != null) {
                    // A settled non-success (including a pre-send budget stop)
                    // still gets EOF so the worker can export a private patch.
                    if (e.kind == RUN_FAILED) {
                        try {
                            rpc.finish(Duration.ofSeconds(4));
                            e.settledSessionFile = sessionFile;
                        } catch (RpcFailure ignored) {
                            // The outer Docker lifetime still forces cleanup.
                        }
                    }
                    e.rpcDiagnostics = diagnostics(rpc, usage);
                }
                throw e;
            }
        }
    }

    private static ObjectNode diagnostics(PiRpc rpc, ObjectNode usage) {
        var result = rpc.outputStats();
        if (!usage.isEmpty()) {
            result.set("usage", usage);
        }
        return result;
    }

    static boolean reportCleanup(Throwable error, PrintStream err) {
        boolean failed = false;
        if (error instanceof RpcFailure rpc && rpc.kind == CLEANUP && rpc.survivors.length != 0) {
            err.println("pi-bridge: observed Pi descendants still alive after cleanup: " + Arrays.toString(rpc.survivors));
        }
        for (Throwable suppressed : error.getSuppressed()) {
            if (suppressed instanceof IOException || suppressed instanceof RpcFailure || suppressed instanceof SecurityException) {
                err.println("pi-bridge: " + CLEANUP.diagnostic);
                failed = true;
            }
            failed |= reportCleanup(suppressed, err);
        }
        return failed;
    }

    private static void checkInterrupted() throws RpcFailure {
        if (Thread.currentThread().isInterrupted()) {
            throw new RpcFailure(CANCELLED);
        }
    }

    private static Path absoluteRealPath(String value) throws IOException {
        Path path = Path.of(value);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException();
        }
        return path.toRealPath();
    }

    private ProcessBuilder processBuilder(Path work, Path home, Path config) {
        var builder = new ProcessBuilder(executable.toString(), "--mode", "rpc", "--no-session", "--no-tools", "--no-extensions");
        builder.command().addAll(List.of("--no-skills", "--no-prompt-templates", "--no-themes", "--no-context-files"));
        builder.directory(work.toFile());
        var childEnv = builder.environment();
        childEnv.clear();
        childEnv.put("PATH", "/usr/bin:/bin");
        childEnv.put("HOME", home.toString());
        childEnv.put("TMPDIR", home.toString());
        childEnv.put("PI_CODING_AGENT_DIR", config.toString());
        return builder;
    }

    private static ObjectNode state(PiRpc rpc) throws RpcFailure {
        JsonNode data = rpc.await(rpc.request(PiRpc.Command.STATE, null));
        JsonNode streaming = data.path("isStreaming");
        if (!streaming.isBoolean()) {
            throw new RpcFailure(PROTOCOL);
        }
        return JSON.createObjectNode().put("isStreaming", streaming.asBoolean());
    }

    private static ObjectNode prompt(PiRpc rpc, String message, @Nullable ObjectNode usage) throws RpcFailure {
        JsonNode data = rpc.await(rpc.request(PiRpc.Command.PROMPT, message));
        String disposition = data.path("disposition").stringValue(null);
        if ("handled".equals(disposition)) {
            return JSON.createObjectNode().put("status", "handled");
        }
        if (!"started".equals(disposition)) {
            // A fresh process has no existing run to which we can safely attribute this prompt.
            throw new RpcFailure(PROTOCOL);
        }
        var run = rpc.awaitSettlement();
        if (usage != null) {
            sessionStats(rpc, usage);
        }
        JsonNode assistant = run.assistant();
        if (run.aborted() || assistant == null) {
            throw new RpcFailure(RUN_FAILED);
        }
        String reason = assistant.path("stopReason").stringValue(null);
        if (!("stop".equals(reason) || "length".equals(reason))) {
            throw new RpcFailure(RUN_FAILED);
        }
        return JSON.createObjectNode().put("status", "settled").put("stopReason", reason).set("text", assistant.path("text"));
    }

    private static void sessionStats(PiRpc rpc, ObjectNode usage) throws RpcFailure {
        JsonNode stats = rpc.sessionStats(Duration.ofMillis(250));
        if (stats == null) {
            return;
        }
        copyCounts(stats, usage, "assistantMessages", "toolCalls");
        var tokens = JSON.createObjectNode();
        copyCounts(stats.path("tokens"), tokens, "input", "output", "cacheRead", "cacheWrite", "total");
        if (!tokens.isEmpty()) {
            usage.set("tokens", tokens);
        }
        var context = JSON.createObjectNode();
        copyCounts(stats.path("contextUsage"), context, "tokens", "contextWindow");
        if (!context.isEmpty()) {
            usage.set("contextUsage", context);
        }
        JsonNode cost = stats.path("cost");
        if (cost.isNumber() && Double.isFinite(cost.doubleValue()) && cost.doubleValue() >= 0) {
            usage.put("cost", cost.doubleValue());
        }
    }

    private static void copyCounts(JsonNode from, ObjectNode to, String... names) {
        for (String name : names) {
            JsonNode number = from.path(name);
            if (number.isIntegralNumber() && number.canConvertToLong() && number.longValue() >= 0) {
                to.put(name, number.longValue());
            }
        }
    }

    static final class Scratch implements AutoCloseable {
        final Path path;

        Scratch() throws IOException {
            this("pi-bridge-");
        }

        Scratch(String prefix) throws IOException {
            path = Files.createTempDirectory(prefix);
        }

        @Override
        public void close() throws IOException {
            long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    return delete(file);
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, @Nullable IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    return delete(dir);
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    checkDeadline();
                    return FileVisitResult.CONTINUE;
                }

                private FileVisitResult delete(Path file) throws IOException {
                    checkDeadline();
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                private void checkDeadline() throws IOException {
                    if (System.nanoTime() >= deadline) {
                        throw new IOException();
                    }
                }
            });
        }
    }
}
