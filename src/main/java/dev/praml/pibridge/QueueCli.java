package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiRpc.JSON;

final class QueueCli {
    private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9_.:-]{1,128}");

    private QueueCli() {
    }

    static boolean supports(String command) {
        return switch (command) {
            case "submit", "list", "status", "cancel", "retry", "worker" -> true;
            default -> false;
        };
    }

    static int run(String[] args, Map<String, String> env, InputStream input, PrintStream out, PrintStream err) {
        try {
            switch (args[0]) {
                case "worker" -> runWorker(args, env, err);
                case "submit" -> {
                    require(args.length == 3);
                    String key = key(args[2]);
                    String prompt = prompt(input);
                    out.println(taskJson(queue(args[1]).submit(key, null, prompt)));
                }
                case "list" -> {
                    require(args.length == 2 || args.length == 3);
                    var before = args.length == 3 ? id(args[2]) : null;
                    var tasks = JSON.createArrayNode();
                    queue(args[1]).list(before).forEach(task -> tasks.add(taskJson(task)));
                    out.println(tasks);
                }
                case "status" -> {
                    boolean showOutput = args.length == 4 && "--verification-output".equals(args[3]);
                    boolean showCheckpoint = args.length == 4 && "--execution-checkpoint".equals(args[3]);
                    require(args.length == 3 || showOutput || showCheckpoint);
                    UUID id = id(args[2]);
                    var status = queue(args[1]).status(id, showOutput, showCheckpoint);
                    var json = statusJson(status);
                    if (status.quota() != null) {
                        json.set("quota", status.quota());
                    }
                    if (showOutput) {
                        json.put("verificationOutput", status.verificationOutput());
                    }
                    if (showCheckpoint) {
                        var checkpoint = status.executionCheckpoint();
                        if (checkpoint == null) {
                            json.putNull("executionCheckpoint");
                        } else {
                            var details = json.putObject("executionCheckpoint");
                            details.put("patchBase64", checkpoint.patchBase64());
                            details.set("diagnostics", checkpoint.diagnostics());
                        }
                    }
                    out.println(json);
                }
                case "cancel" -> {
                    require(args.length == 3);
                    out.println(taskJson(queue(args[1]).cancel(id(args[2]))));
                }
                case "retry" -> {
                    require(args.length == 4);
                    UUID retryOf = id(args[2]);
                    String key = key(args[3]);
                    out.println(taskJson(queue(args[1]).submit(key, retryOf, null)));
                }
                default -> throw new IllegalArgumentException();
            }
            return 0;
        } catch (DockerWorker.InvalidOptions e) {
            err.println("pi-bridge: " + e.getMessage());
            return 2;
        } catch (IllegalArgumentException e) {
            err.println("pi-bridge: invalid queue or worker options, task ID, idempotency key or prompt input (see --help)");
            return 2;
        } catch (TaskQueue.Refusal | DockerWorker.Failure e) {
            err.println("pi-bridge: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        } catch (IOException | SQLException | SecurityException | UnsupportedOperationException | JacksonException e) {
            if (e instanceof SQLiteException sql && (sql.getErrorCode() & 0xff) == SQLiteErrorCode.SQLITE_BUSY.code) {
                err.println("pi-bridge: queue database busy; retry the command or restart the worker");
            } else {
                err.println("pi-bridge: local queue or worker operation failed");
            }
            return 1;
        }
    }

    private static void runWorker(String[] args,
            Map<String, String> env,
            PrintStream err) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        require(args.length >= 4 && args.length <= 6);
        if ("docker".equals(args[1])) {
            require(args.length <= 5);
            var docker = DockerWorker.configure(args[3], env, args.length == 5 ? args[4] : "30");
            new LocalWorker(docker, err).run(new QueueDatabase(Path.of(args[2])));
            return;
        }
        require("run".equals(args[1]));
        int concurrency = args.length == 6 ? Integer.parseInt(args[5]) : 1;
        require(concurrency >= 1 && concurrency <= LocalWorker.MAX_CONCURRENCY);
        PiExecution execution;
        try {
            execution = PiExecution.configure(args[3], env, args.length >= 5 ? args[4] : "30");
        } catch (IOException e) {
            throw new IllegalArgumentException();
        }
        new LocalWorker(execution, concurrency, err).run(new QueueDatabase(Path.of(args[2])));
    }

    private static TaskQueue queue(String path) throws IOException, SQLException, TaskQueue.Refusal {
        return new TaskQueue(new QueueDatabase(Path.of(path)));
    }

    private static String prompt(InputStream input) {
        try {
            return PiBridge.readPrompt(input);
        } catch (IOException e) {
            throw new IllegalArgumentException();
        }
    }

    private static String key(String value) {
        require(KEY.matcher(value).matches());
        return value;
    }

    private static UUID id(String value) {
        UUID id = UUID.fromString(value);
        require(id.toString().equals(value));
        return id;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }

    // Explicit JSON keeps the CLI schema identical for the JVM and closed-world native image.
    private static ObjectNode taskJson(TaskQueue.Task task) {
        var result = JSON.createObjectNode().put("id", task.id().toString());
        var retryOf = task.retryOf();
        return result
                .put("retryOf", retryOf == null ? null : retryOf.toString())
                .put("state", task.state().name())
                .put("createdAt", task.createdAt())
                .put("updatedAt", task.updatedAt());
    }

    private static ObjectNode statusJson(TaskQueue.Status status) {
        var result = JSON.createObjectNode();
        result.set("task", taskJson(status.task()));
        result.set("result", status.result());
        var audit = result.putArray("audit");
        for (var event : status.audit()) {
            var from = event.from();
            audit
                    .addObject()
                    .put("from", from == null ? null : from.name())
                    .put("to", event.to().name())
                    .put("reason", event.reason())
                    .put("at", event.at());
        }
        return result;
    }
}
