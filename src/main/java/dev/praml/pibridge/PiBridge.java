package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.PiRpc.JSON;

public final class PiBridge {
    static final int PROMPT_LIMIT = 16 * 1024;
    private static final String USAGE = """
            Usage: java -jar pi-bridge-0.0.6-SNAPSHOT.jar state|prompt /absolute/path/to/pi [timeout-seconds]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar submit /absolute/queue-dir idempotency-key < prompt.txt
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar list /absolute/queue-dir [before-task-id]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar status /absolute/queue-dir task-id [--verification-output|--execution-checkpoint]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar cancel /absolute/queue-dir task-id
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar retry /absolute/queue-dir task-id new-idempotency-key
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar worker run /absolute/queue-dir /absolute/pi [timeout-seconds] [concurrency]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar worker docker /absolute/queue-dir image [timeout-seconds]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar github poll config.yaml /absolute/queue-dir [--once]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar github dispatch /absolute/config.yaml /absolute/queue-dir
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar github preview config.yaml /absolute/queue-dir owner/repo thread
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar github run config.yaml /absolute/queue-dir owner/repo thread
                       digest base-sha image [timeout-seconds] test-argv-json
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar github resume|quota-check config.yaml /absolute/queue-dir task-id
                       base-commit image [seconds] '["test-command","argument"]'
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar github reconcile config.yaml /absolute/queue-dir task-id
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar coordinator run ROOT CLONE OWNER/REPO REPO-ID BASE-BRANCH PI AGENT-DIR
                       PROVIDER MODEL THINKING ISSUE [--submit|--confirm-stopped]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar issues poll /absolute/config.json [--once]
                   java -jar pi-bridge-0.0.6-SNAPSHOT.jar issues recover /absolute/config.json OWNER/REPO ISSUE --confirm-stopped
            coordinator run is local and foreground only; --submit reads a trusted assignment from stdin.
            GitHub resume inspects state unless PI_BRIDGE_QUOTA_RESUME=owner-confirmed. quota-check is off by default (see GITHUB.md).
            Queue commands use SQLite JNI; use --enable-native-access=ALL-UNNAMED before -jar.""";

    private PiBridge() {
    }

    public static void main(String[] args) {
        int exit = withShutdown(args, () -> run(args, System.getenv(), System.in, System.out, System.err));
        if (exit != 0) {
            System.exit(exit);
        }
    }

    static int withShutdown(String[] args, IntSupplier command) {
        Thread caller = Thread.currentThread();
        var cleaned = new CountDownLatch(1);
        Runtime runtime = Runtime.getRuntime();
        Thread hook = new Thread(() -> {
            caller.interrupt();
            try {
                boolean docker = args.length > 1 && "worker".equals(args[0]) && "docker".equals(args[1]);
                boolean github = args.length > 1 && "github".equals(args[0]) && List
                        .of("run", "resume", "dispatch", "quota-check")
                        .contains(args[1]);
                cleaned.await(docker || github ? 18 : 6, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "pi-bridge-shutdown");
        runtime.addShutdownHook(hook);
        try {
            return command.getAsInt();
        } finally {
            cleaned.countDown();
            try {
                runtime.removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // A signal already started shutdown. Let the hook wait for cleanup.
            }
        }
    }

    static int run(String[] args, Map<String, String> env, InputStream input, PrintStream out, PrintStream err) {
        if (args.length == 1 && "--help".equals(args[0])) {
            out.println(USAGE);
            return 0;
        }
        if (args.length > 0 && "coordinator".equals(args[0])) {
            return CoordinatorCli.run(args, env, input, out, err);
        }
        if (args.length > 0 && "issues".equals(args[0])) {
            return IssueControlCli.run(args, env, err);
        }
        if (args.length > 0 && "github".equals(args[0])) {
            return GithubCli.run(args, env, out, err);
        }
        if (args.length > 0 && QueueCli.supports(args[0])) {
            return QueueCli.run(args, env, input, out, err);
        }
        PiExecution execution;
        @Nullable String message;
        try {
            if (args.length < 2 || args.length > 3 || !("state".equals(args[0]) || "prompt".equals(args[0]))) {
                throw new IllegalArgumentException();
            }
            execution = PiExecution.configure(args[1], env, args.length == 3 ? args[2] : "30");
            message = "prompt".equals(args[0]) ? readPrompt(input) : null;
        } catch (IllegalArgumentException | IOException | SecurityException e) {
            err.println("pi-bridge: invalid options, local path or prompt input");
            err.println(USAGE);
            return 2;
        }

        JsonNode result;
        try {
            result = execution.run(message);
        } catch (RpcFailure e) {
            err.println("pi-bridge: " + e.getMessage());
            PiExecution.reportCleanup(e, err);
            return switch (e.kind) {
                case TIMEOUT, SHUTDOWN_TIMEOUT -> 124;
                case CANCELLED -> 130;
                default -> 1;
            };
        } catch (IOException | SecurityException e) {
            err.println("pi-bridge: local workspace setup or cleanup failed");
            PiExecution.reportCleanup(e, err);
            return 1;
        }
        out.println(JSON.writeValueAsString(result));
        return 0;
    }

    static String readPrompt(InputStream input) throws IOException {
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
}
