package dev.praml.pibridge;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.PiRpc.JSON;

/**
 * Fake child speaking only the installed Pi protocol shapes used by the bridge.
 */
public final class SyntheticPi {
    private static final String MARKER = "SYNTHETIC_SENSITIVE_MARKER";

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if ("linger".equals(mode)) {
            Thread.sleep(60_000);
            return;
        }
        if (args.length > 1) {
            validateLaunch(Arrays.asList(args).subList(1, args.length));
        }
        if ("blocked-input".equals(mode)) {
            Thread.sleep(60_000);
            return;
        }
        try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            var first = read(in);
            if ("queue-fixture".equals(mode)) {
                require("prompt".equals(first.path("type").stringValue()));
                String job = first.path("message").stringValue();
                if (job.startsWith("block-")) {
                    require(job.matches("block-[a-z0-9-]+"));
                    Path config = Path.of(System.getenv("PI_CODING_AGENT_DIR"));
                    Path partial = Files.writeString(config.resolve(job + ".tmp"), Long.toString(ProcessHandle.current().pid()));
                    Files.move(partial, config.resolve(job + ".pid"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    mode = "hang";
                } else {
                    mode = switch (job) {
                        case "test-timeout" -> "unsettled";
                        case "test-failure" -> "provider-error";
                        case "test-output-limit" -> "oversized-result";
                        default -> "prompt";
                    };
                }
            }
            switch (mode) {
                case "state", "bad-exit", "late-invalid", "shutdown-hang" -> {
                    System.err.print(MARKER);
                    response(first, JSON.createObjectNode().put("isStreaming", false).put("model", MARKER));
                }
                case "silent-stats" -> {
                    require("get_session_stats".equals(first.path("type").stringValue()));
                    require(in.readLine() == null); // No reply; the bridge must proceed to EOF anyway.
                    return;
                }
                case "reverse" -> {
                    var second = read(in);
                    emit("{\"type\":\"agent_start\"}");
                    response(second, JSON.createObjectNode().put("received", 2));
                    // Raw Unicode separators inside a string must not split a record.
                    String prefix = "{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"text_delta\",";
                    emit(prefix + "\"delta\":\"first\u2028second\u2029third\"}}\r");
                    response(first, JSON.createObjectNode().put("received", 1));
                }
                case "prompt", "provider-error", "aborted", "oversized-result" -> {
                    require("prompt".equals(first.path("type").stringValue()) && first.path("message").isString());
                    emit("{\"type\":\"agent_start\"}");
                    emit("{\"type\":\"agent_end\",\"messages\":[],\"willRetry\":true}");
                    emit("{\"type\":\"agent_start\"}");
                    var event = JSON.createObjectNode().put("type", "message_end");
                    var message = event
                            .putObject("message")
                            .put("role", "assistant")
                            .put("stopReason", "provider-error".equals(mode) ? "error" : "stop")
                            .put("errorMessage", MARKER);
                    String reply = "oversized-result".equals(mode) ? "界".repeat(43_685) : first.path("message").stringValue();
                    message.putArray("content").addObject().put("type", "text").put("text", reply);
                    emit(event.toString());
                    emit("{\"type\":\"agent_settled\",\"aborted\":" + "aborted".equals(mode) + "}");
                    // The caller must not miss a settlement emitted before the prompt response.
                    response(first, JSON.createObjectNode().put("disposition", "started"));
                }
                case "large-assistant", "malformed-large-assistant", "projected-text-limit" -> {
                    response(first, JSON.createObjectNode().put("disposition", "started"));
                    assistantFrame(mode);
                    emit("{\"type\":\"agent_settled\",\"aborted\":false}");
                }
                case "handled", "queued", "unsettled" -> {
                    response(first, JSON.createObjectNode().put("disposition", "unsettled".equals(mode) ? "started" : mode));
                }
                case "rejected" -> emit(JSON
                        .createObjectNode()
                        .put("type", "response")
                        .put("id", first.path("id").stringValue())
                        .put("command", first.path("type").stringValue())
                        .put("success", false)
                        .put("error", MARKER)
                        .toString());
                case "wrong-id", "wrong-command", "invalid-success" -> {
                    var result = envelope(first);
                    switch (mode) {
                        case "wrong-id" -> result.put("id", MARKER);
                        case "wrong-command" -> result.put("command", MARKER);
                        default -> result.put("success", "true");
                    }
                    emit(result.toString());
                }
                case "empty" -> emit("");
                case "malformed" -> emit("{\"type\":" + MARKER);
                case "duplicate" -> emit("{\"type\":\"agent_start\",\"type\":\"agent_start\"}");
                case "trailing" -> emit("{\"type\":\"agent_start\"}{\"type\":\"agent_start\"}");
                case "invalid-utf8" -> {
                    System.out.write(new byte[]{(byte) 0xc3, '\n'});
                    System.out.flush();
                }
                case "truncated" -> {
                    System.out.print(envelope(first));
                    return;
                }
                case "eof" -> {
                    return;
                }
                case "wire-limit" -> {
                    System.out.print("{\"type\":\"agent_end\",\"messages\":[\"");
                    byte[] chunk = "x".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8);
                    for (int i = 0; i < 520; i++) {
                        System.out.write(chunk);
                        System.out.flush();
                    }
                }
                case "payload-limit" -> response(first, JSON.createObjectNode().put("value", "x".repeat(PiRpc.FRAME_LIMIT)));
                case "structure-limit" -> emit("{\"type\":\"agent_end\",\"messages\":" + "[".repeat(65) + "0" + "]".repeat(65) + "}");
                case "malformed-advisory" -> emit("{\"type\":\"agent_end\",\"messages\":[{\"a\":1,\"a\":2}]}");
                case "high-traffic" -> {
                    String event = "{\"type\":\"message_update\",\"delta\":\"" + "x".repeat(64 * 1024) + "\"}";
                    for (int i = 0; i < 160; i++) {
                        emit(event);
                        System.err.print(MARKER + "x".repeat(8192));
                    }
                    // Put type after a large unused field. UTF-8 needs to survive chunk splits.
                    emit("{\"messages\":[\"" + "x".repeat(8191) + "界".repeat(110_000) + "\"],\"type\":\"agent_end\"}\r");
                    response(first, JSON.createObjectNode().put("isStreaming", false));
                }
                case "tree" -> {
                    String classPath = System.getProperty("java.class.path");
                    var child = new ProcessBuilder(javaBin(), "-cp", classPath, SyntheticPi.class.getName(), "linger").start();
                    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                        try {
                            child.waitFor();
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }));
                    String config = System.getenv("PI_CODING_AGENT_DIR");
                    Path marker = config == null ? Path.of("pids") : Path.of(config, "pids");
                    Path partial = Files.writeString(marker.resolveSibling("pids.partial"), ProcessHandle
                            .current()
                            .pid() + " " + child.pid());
                    Files.move(partial, marker, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                }
                case "hang" -> {
                }
                default -> throw new AssertionError("Unexpected fixture mode");
            }
            while (in.readLine() != null) { /* Wait for bridge shutdown. */ }
            if ("bad-exit".equals(mode)) {
                System.exit(23);
            }
            if ("late-invalid".equals(mode)) {
                emit(MARKER);
            }
            if ("shutdown-hang".equals(mode)) {
                Thread.sleep(60_000);
            }
        }
    }

    private static void assistantFrame(String mode) throws Exception {
        if ("projected-text-limit".equals(mode)) {
            String block = "{\"type\":\"text\",\"text\":\"" + "x".repeat(140 * 1024) + "\"}";
            String head = "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"stop\",\"content\":[";
            emit(head + block + "," + block + "]}}");
            return;
        }
        if ("large-assistant".equals(mode)) {
            String start = "{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"toolUse\",\"content\":[";
            String tool = "{\"type\":\"toolCall\",\"name\":\"write\",\"arguments\":{\"content\":\"";
            emit(start + tool + "x".repeat(320_000) + "\"}}]}}");
        }
        // Reorder content, role, reason and outer type; even a text field in a non-text block is ignored.
        String prefix = "{\"message\":{\"content\":[{\"text\":\"first界\",\"type\":\"text\"},{\"text\":\"" + MARKER;
        System.out.writeBytes(prefix.getBytes(StandardCharsets.UTF_8));
        byte[] chunk = "x".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < ("large-assistant".equals(mode) ? 432 : 6); i++) {
            System.out.write(chunk);
        }
        String trailer = "\"role\":\"assistant\",\"stopReason\":\"stop\"},\"type\":\"message_end\"}";
        if ("malformed-large-assistant".equals(mode)) {
            emit("\",\"type\":\"thinking\",\"extra\":{\"a\":1,\"a\":2}}]," + trailer);
        } else {
            emit("\",\"type\":\"thinking\"},{\"type\":\"text\",\"text\":\"second\\nline\"}]," + trailer + "\r");
        }
    }

    private static void validateLaunch(List<String> args) {
        var expected = new ArrayList<>(List.of("--mode", "rpc", "--no-session", "--no-tools", "--no-extensions"));
        expected.addAll(List.of("--no-skills", "--no-prompt-templates", "--no-themes", "--no-context-files"));
        require(args.equals(expected));
        require(System.getenv("SYNTHETIC_PARENT_SECRET") == null);
        require(System.getenv("PATH").equals("/usr/bin:/bin"));
        var home = Path.of(System.getenv("HOME"));
        Path parent = home.getParent();
        require(parent != null && parent.equals(Path.of("").toAbsolutePath().getParent()));
        require(home.toString().equals(System.getenv("TMPDIR")));
        require(Files.isDirectory(Path.of(System.getenv("PI_CODING_AGENT_DIR"))));
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError("Synthetic fixture assertion failed");
        }
    }

    private static JsonNode read(BufferedReader reader) throws Exception {
        return JSON.readTree(reader.readLine());
    }

    private static tools.jackson.databind.node.ObjectNode envelope(JsonNode command) {
        return JSON
                .createObjectNode()
                .put("type", "response")
                .put("id", command.path("id").stringValue())
                .put("command", command.path("type").stringValue())
                .put("success", true);
    }

    private static void response(JsonNode command, JsonNode data) {
        var result = envelope(command);
        result.set("data", data);
        emit(result.toString());
    }

    private static void emit(String record) {
        System.out.writeBytes((record + "\n").getBytes(StandardCharsets.UTF_8));
        System.out.flush();
    }

    private static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }
}
