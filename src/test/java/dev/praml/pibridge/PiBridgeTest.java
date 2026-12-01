package dev.praml.pibridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static dev.praml.pibridge.PiRpc.Command.PROMPT;
import static dev.praml.pibridge.PiRpc.Command.STATE;
import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.RpcFailure.Kind.BUSY;
import static dev.praml.pibridge.RpcFailure.Kind.CANCELLED;
import static dev.praml.pibridge.RpcFailure.Kind.START;
import static dev.praml.pibridge.RpcFailure.Kind.TIMEOUT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(15)
class PiBridgeTest {
    @TempDir
    Path temp;

    @Test
    void stateOutputsOnlySelectedDataAndNormalShutdown() throws Exception {
        Result result = cli("state", "state", "");
        assertEquals(new Result(0, "{\"isStreaming\":false}" + System.lineSeparator(), ""), result);
    }

    @Test
    void promptWaitsForSettlementAndReturnsOnlyEscapedFinalText() throws Exception {
        String message = "one\n\u2028two\u001b[0m";
        Result result = cli("prompt", "prompt", message);
        assertEquals(0, result.code);
        assertEquals("", result.err);
        assertEquals(1, result.out.lines().count());
        assertFalse(result.out.contains("\u001b"));
        var output = JSON.readTree(result.out);
        assertEquals("settled", output.path("status").stringValue());
        assertEquals(message, output.path("text").path(0).stringValue());
        assertFalse(result.out.contains("SYNTHETIC_SENSITIVE_MARKER"));
    }

    @Test
    void handledPromptDoesNotWaitForSettlement() throws Exception {
        Result result = cli("prompt", "handled", "test");
        assertEquals(0, result.code);
        assertEquals("handled", JSON.readTree(result.out).path("status").stringValue());
    }

    @Test
    void responsesAreMatchedByIdWithEventsInterleavedAndCrlfAccepted() throws Exception {
        try (var rpc = new PiRpc(child("reverse"), Duration.ofSeconds(8))) {
            var first = rpc.request(STATE, null);
            var second = rpc.request(STATE, null);
            assertEquals(1, rpc.await(first).path("received").intValue());
            assertEquals(2, rpc.await(second).path("received").intValue());
            rpc.finish();
        }
    }

    @Test
    void optionalStatsMayBeSkippedWithoutPreventingGracefulExit() throws Exception {
        try (var rpc = new PiRpc(child("silent-stats"), Duration.ofSeconds(8))) {
            assertEquals(null, rpc.sessionStats(Duration.ZERO));
            rpc.finish();
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            empty, PROTOCOL
            malformed, PROTOCOL
            duplicate, PROTOCOL
            trailing, PROTOCOL
            invalid-utf8, PROTOCOL
            truncated, PROTOCOL
            wrong-id, PROTOCOL
            wrong-command, PROTOCOL
            invalid-success, PROTOCOL
            eof, EOF
            wire-limit, RPC_FRAME_LIMIT
            payload-limit, RPC_PAYLOAD_LIMIT
            structure-limit, RPC_STRUCTURE_LIMIT
            malformed-advisory, PROTOCOL
            rejected, REJECTED
            bad-exit, EXIT
            late-invalid, PROTOCOL
            """)
    void failsClosedWithSanitizedDiagnostics(String mode, RpcFailure.Kind error) throws Exception {
        Result result = cli("state", mode, "");
        assertEquals(1, result.code);
        assertEquals("", result.out);
        assertEquals("pi-bridge: " + error.diagnostic + System.lineSeparator(), result.err);
    }

    @Test
    void validHighVolumeAndLargeAdvisoryFrameDoNotTerminateRpc() throws Exception {
        Result result = cli("state", "high-traffic", "");
        assertEquals(new Result(0, "{\"isStreaming\":false}" + System.lineSeparator(), ""), result);
    }

    @Test
    void largeAssistantFitsInSmallHeapAndRetainsOnlyText() throws Exception {
        String executable = launcher("large-assistant").toString();
        var builder = new ProcessBuilder(javaBin(), "-Xmx24m", "-cp", classPath(), PiBridge.class.getName(), "prompt", executable, "12");
        Process process = builder.start();
        try {
            try (var input = process.getOutputStream()) {
                input.write("test".getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(process.waitFor(13, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            var output = JSON.readTree(process.getInputStream());
            assertEquals(JSON.createArrayNode().add("first界").add("second\nline"), output.path("text"));
        } finally {
            process.destroyForcibly();
        }
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            malformed-large-assistant, PROTOCOL, 1
            projected-text-limit, RPC_PAYLOAD_LIMIT, 1
            provider-error, RUN_FAILED, 1
            aborted, RUN_FAILED, 1
            queued, PROTOCOL, 1
            unsettled, TIMEOUT, 124
            shutdown-hang, SHUTDOWN_TIMEOUT, 124
            """)
    void detectsRunAndShutdownFailures(String mode, RpcFailure.Kind error, int code) throws Exception {
        Result result = cli("shutdown-hang".equals(mode) ? "state" : "prompt", mode, "test");
        assertEquals(code, result.code);
        assertEquals("", result.out);
        assertEquals("pi-bridge: " + error.diagnostic + System.lineSeparator(), result.err);
    }

    @Test
    void inputAndExecutableValidationHappenBeforeLaunch() throws Exception {
        assertEquals(2, run(new String[]{"state", "pi"}, new byte[0]).code);
        assertEquals(2, run(new String[]{"state", temp.toString()}, new byte[0]).code);
        Path fixture = launcher("state");
        var args = new String[]{"prompt", fixture.toString()};
        assertEquals(2, run(args, new byte[PiBridge.PROMPT_LIMIT + 1]).code);
        assertEquals(2, run(args, new byte[]{(byte) 0xc3}).code);
        assertEquals(2, run(args, new byte[0]).code);
        assertEquals(2, run(new String[]{"state", fixture.toString(), "0"}, new byte[0]).code);
        Files.writeString(fixture, "#!/invalid/fixture-interpreter\n");
        Result notStarted = run(new String[]{"state", fixture.toString()}, new byte[0]);
        assertEquals(1, notStarted.code);
        assertEquals("pi-bridge: " + START.diagnostic + System.lineSeparator(), notStarted.err);
    }

    @Test
    void deadlineAlsoBoundsBlockedStdinAndPendingQueue() throws Exception {
        try (var rpc = new PiRpc(child("blocked-input"), Duration.ofSeconds(1))) {
            String big = "x".repeat(PiRpc.FRAME_LIMIT / 2);
            var first = rpc.request(PROMPT, big);
            for (int i = 1; i < 8; i++) {
                rpc.request(PROMPT, big);
            }
            assertEquals(BUSY, assertThrows(RpcFailure.class, () -> rpc.request(STATE, null)).kind);
            assertEquals(TIMEOUT, assertThrows(RpcFailure.class, () -> rpc.await(first)).kind);
        }
    }

    @Test
    void interruptionCancelsAndCleansUpChildAndObservedDescendant() throws Exception {
        long[] pids;
        try {
            try (var rpc = new PiRpc(child("tree"), Duration.ofSeconds(10))) {
                var call = rpc.request(STATE, null);
                pids = awaitPids(temp.resolve("pids"));
                Thread.currentThread().interrupt();
                assertEquals(CANCELLED, assertThrows(RpcFailure.class, () -> rpc.await(call)).kind);
            }
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertExited(pids);
    }

    @Test
    void sigtermCancelsTheCliAndCleansUpItsChildTree() throws Exception {
        Path config = Files.createDirectory(temp.resolve("dedicated-fixture-config"));
        var process = new ProcessBuilder(javaBin(), "-cp", classPath(), PiBridge.class.getName(), "state", launcher("tree").toString());
        process.environment().put("PI_BRIDGE_AGENT_DIR", config.toString());
        Process cli = process.start();
        try {
            long[] pids = awaitPids(config.resolve("pids"));
            assertTrue(cli.toHandle().destroy());
            assertTrue(cli.waitFor(6, TimeUnit.SECONDS));
            assertNotEquals(0, cli.exitValue());
            assertExited(pids);
        } finally {
            cli.destroyForcibly();
        }
    }

    static void assertExited(long... pids) throws Exception {
        for (long pid : pids) {
            var handle = ProcessHandle.of(pid);
            if (handle.isPresent()) {
                handle.get().onExit().get(2, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void actualCliDoesNotForwardParentEnvironment() throws Exception {
        var process = new ProcessBuilder(javaBin(), "-cp", classPath(), PiBridge.class.getName(), "state", launcher("state").toString());
        process.environment().remove("PI_BRIDGE_AGENT_DIR");
        process.environment().put("SYNTHETIC_PARENT_SECRET", "SYNTHETIC_SENSITIVE_MARKER");
        Process cli = process.start();
        try {
            assertTrue(cli.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, cli.exitValue());
            assertEquals(0, cli.getErrorStream().readAllBytes().length);
        } finally {
            cli.destroyForcibly();
        }
    }

    private static long[] awaitPids(Path file) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(file)) {
                String[] parts = Files.readString(file).trim().split(" ", -1);
                if (parts.length == 2 && !parts[1].isEmpty()) {
                    return new long[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])};
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("No fixture PID file");
    }

    private Result cli(String command, String mode, String input) throws Exception {
        String timeout = "unsettled".equals(mode) ? "2" : "8";
        return run(new String[]{command, launcher(mode).toString(), timeout}, input.getBytes(StandardCharsets.UTF_8));
    }

    private static Result run(String[] args, byte[] input) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var stdout = new PrintStream(out, true, StandardCharsets.UTF_8);
        var stderr = new PrintStream(err, true, StandardCharsets.UTF_8);
        int code = PiBridge.run(args, Map.of(), new ByteArrayInputStream(input), stdout, stderr);
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path launcher(String mode) throws Exception {
        return launcher(temp, mode);
    }

    static Path launcher(Path directory, String mode) throws Exception {
        Path path = directory.resolve("synthetic executable");
        String fixture = SyntheticPi.class.getName();
        String command = String.join(" ", "exec", quote(javaBin()), "-cp", quote(classPath()), fixture, quote(mode), "\"$@\"");
        Files.writeString(path, "#!/bin/sh\n" + command + "\n");
        assertTrue(path.toFile().setExecutable(true, true));
        return path;
    }

    private ProcessBuilder child(String mode) {
        return new ProcessBuilder(javaBin(), "-cp", classPath(), SyntheticPi.class.getName(), mode).directory(temp.toFile());
    }

    static String javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    static String classPath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private record Result(int code, String out, String err) {
    }
}
