package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.RpcFailure.Kind.CLEANUP;
import static dev.praml.pibridge.RpcFailure.Kind.PROTOCOL;
import static dev.praml.pibridge.RpcFailure.Kind.RUN_FAILED;

public final class PiBridge {
    static final int PROMPT_LIMIT = 16 * 1024;
    private static final String USAGE = "Usage: java -jar pi-bridge-0.0.1.jar state|prompt /absolute/path/to/pi [timeout-seconds]";

    private PiBridge() {
    }

    public static void main(String[] args) {
        Thread caller = Thread.currentThread();
        var cleaned = new CountDownLatch(1);
        Runtime runtime = Runtime.getRuntime();
        Thread hook = new Thread(() -> {
            caller.interrupt();
            try {
                cleaned.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "pi-bridge-shutdown");
        runtime.addShutdownHook(hook);
        int exit;
        try {
            exit = run(args, System.getenv(), System.in, System.out, System.err);
        } finally {
            cleaned.countDown();
            try {
                runtime.removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // A signal already started shutdown. Let the hook wait for cleanup.
            }
        }
        if (exit != 0) {
            System.exit(exit);
        }
    }

    static int run(String[] args, Map<String, String> env, InputStream input, PrintStream out, PrintStream err) {
        if (args.length == 1 && "--help".equals(args[0])) {
            out.println(USAGE);
            return 0;
        }
        Path executable;
        @Nullable Path agentDir;
        Duration timeout;
        @Nullable String message;
        try {
            if (args.length < 2 || args.length > 3 || !("state".equals(args[0]) || "prompt".equals(args[0]))) {
                throw new IllegalArgumentException();
            }
            executable = absoluteRealPath(args[1]);
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
                throw new IllegalArgumentException();
            }
            String configured = env.get("PI_BRIDGE_AGENT_DIR");
            agentDir = configured == null ? null : absoluteRealPath(configured);
            if (agentDir != null && !Files.isDirectory(agentDir)) {
                throw new IllegalArgumentException();
            }
            int seconds = args.length == 3 ? Integer.parseInt(args[2]) : 30;
            if (seconds < 1 || seconds > 300) {
                throw new IllegalArgumentException();
            }
            timeout = Duration.ofSeconds(seconds);
            message = "prompt".equals(args[0]) ? readPrompt(input) : null;
        } catch (IllegalArgumentException | IOException | SecurityException e) {
            err.println("pi-bridge: invalid options, local path or prompt input");
            err.println(USAGE);
            return 2;
        }

        JsonNode result;
        try (var scratch = new Scratch()) {
            Path home = Files.createDirectory(scratch.path.resolve("home"));
            Path work = Files.createDirectory(scratch.path.resolve("work"));
            Path config = agentDir == null ? Files.createDirectory(home.resolve("agent")) : agentDir;
            try (var rpc = new PiRpc(processBuilder(executable, work, home, config), timeout)) {
                result = message == null ? state(rpc) : prompt(rpc, message);
                rpc.finish();
            }
        } catch (RpcFailure e) {
            err.println("pi-bridge: " + e.getMessage());
            for (Throwable suppressed : e.getSuppressed()) {
                if (suppressed instanceof IOException || suppressed instanceof RpcFailure) {
                    err.println("pi-bridge: " + CLEANUP.diagnostic);
                }
            }
            return switch (e.kind) {
                case TIMEOUT -> 124;
                case CANCELLED -> 130;
                default -> 1;
            };
        } catch (IOException | SecurityException e) {
            err.println("pi-bridge: local workspace setup or cleanup failed");
            return 1;
        }
        out.println(JSON.writeValueAsString(result));
        return 0;
    }

    private static Path absoluteRealPath(String value) throws IOException, InvalidPathException {
        Path path = Path.of(value);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException();
        }
        return path.toRealPath();
    }

    static ProcessBuilder processBuilder(Path executable, Path work, Path home, Path config) {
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

    private static String readPrompt(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(PROMPT_LIMIT + 1);
        if (bytes.length > PROMPT_LIMIT) {
            throw new IllegalArgumentException();
        }
        String message = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (message.isBlank()) {
            throw new IllegalArgumentException();
        }
        return message;
    }

    private static JsonNode state(PiRpc rpc) throws RpcFailure {
        JsonNode data = rpc.await(rpc.request(PiRpc.Command.STATE, null));
        JsonNode streaming = data.path("isStreaming");
        if (!streaming.isBoolean()) {
            throw new RpcFailure(PROTOCOL);
        }
        return JSON.createObjectNode().put("isStreaming", streaming.asBoolean());
    }

    private static JsonNode prompt(PiRpc rpc, String message) throws RpcFailure {
        JsonNode data = rpc.await(rpc.request(PiRpc.Command.PROMPT, message));
        String disposition = data.path("disposition").stringValue(null);
        if ("handled".equals(disposition)) {
            return JSON.createObjectNode().put("status", "handled");
        }
        if (!"started".equals(disposition)) {
            // There is no existing run in this one-shot CLI to which we could safely attribute it.
            throw new RpcFailure(PROTOCOL);
        }
        var run = rpc.awaitSettlement();
        JsonNode assistant = run.assistant();
        if (run.aborted() || assistant == null) {
            throw new RpcFailure(RUN_FAILED);
        }
        String reason = assistant.path("stopReason").stringValue(null);
        if (!("stop".equals(reason) || "length".equals(reason))) {
            throw new RpcFailure(RUN_FAILED);
        }
        var result = JSON.createObjectNode().put("status", "settled").put("stopReason", reason);
        var text = result.putArray("text");
        JsonNode content = assistant.path("content");
        if (!content.isArray()) {
            throw new RpcFailure(PROTOCOL);
        }
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").stringValue(null))) {
                String value = block.path("text").stringValue(null);
                if (value == null) {
                    throw new RpcFailure(PROTOCOL);
                }
                text.add(value);
            }
        }
        return result;
    }

    private static final class Scratch implements AutoCloseable {
        final Path path;

        Scratch() throws IOException {
            path = Files.createTempDirectory("pi-bridge-");
        }

        @Override
        public void close() throws IOException {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, @Nullable IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }
}
