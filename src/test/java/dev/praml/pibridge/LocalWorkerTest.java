package dev.praml.pibridge;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static dev.praml.pibridge.PiBridgeTest.assertExited;
import static dev.praml.pibridge.PiBridgeTest.classPath;
import static dev.praml.pibridge.PiBridgeTest.javaBin;
import static dev.praml.pibridge.PiBridgeTest.launcher;
import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.WORKER_LOCKED;
import static dev.praml.pibridge.TaskQueue.State.CANCELLED;
import static dev.praml.pibridge.TaskQueue.State.CANCEL_REQUESTED;
import static dev.praml.pibridge.TaskQueue.State.FAILED;
import static dev.praml.pibridge.TaskQueue.State.INTERRUPTED;
import static dev.praml.pibridge.TaskQueue.State.QUEUED;
import static dev.praml.pibridge.TaskQueue.State.RUNNING;
import static dev.praml.pibridge.TaskQueue.State.SUCCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class LocalWorkerTest {
    @TempDir
    Path temp;
    private Path dir;
    private Path config;
    private Path pi;
    private TaskQueue queue;

    @BeforeEach
    void prepare() throws Exception {
        dir = temp.resolve("local queue");
        config = Files.createDirectory(temp.resolve("fixture config"));
        pi = launcher(temp, "queue-fixture");
        queue = new TaskQueue(new QueueDatabase(dir));
    }

    @Test
    void cliValidatesInputAndDoesNotPrintPromptsKeysOrRawFailureDetails() throws Exception {
        assertEquals(2, cli("", "status", "1-1-1-1-1").code);
        assertEquals(2, cli("synthetic", "submit", "bad/key").code);
        assertEquals(2, cli("x".repeat(PiBridge.PROMPT_LIMIT + 1), "submit", "too-long").code);
        assertEquals(2, cli(" ", "submit", "blank").code);
        assertEquals(2, cli(new byte[]{(byte) 0xc3}, "submit", "invalid-utf-8").code);
        assertEquals(2, cli("", "worker", pi.toString(), "30", "9").code);
        assertEquals("[]", cli("", "list").out.strip());
        var submit = cli("SYNTHETIC_INPUT", "submit", "synthetic-key");
        assertEquals(0, submit.code);
        assertEquals("", submit.err);
        UUID id = UUID.fromString(JSON.readTree(submit.out).path("id").stringValue());
        for (var result : List.of(submit, cli("", "list"), cli("", "status", id.toString()))) {
            assertEquals(0, result.code);
            assertFalse(result.out.contains("SYNTHETIC_INPUT"));
            assertFalse(result.out.contains("synthetic-key"));
        }
        assertEquals(submit, cli("SYNTHETIC_INPUT", "submit", "synthetic-key"));
        var conflict = cli("different", "submit", "synthetic-key");
        assertEquals(1, conflict.code);
        assertEquals("", conflict.out);
        assertFalse(conflict.err.contains("synthetic-key"));
        assertEquals(0, cli("", "cancel", id.toString()).code);
        var result = cli("", "retry", id.toString(), "retry-key");
        assertEquals(0, result.code);
        var retry = JSON.readTree(result.out);
        assertEquals(id.toString(), retry.path("retryOf").stringValue());
        assertNotEquals(id.toString(), retry.path("id").stringValue());
        assertEquals(CANCELLED, queue.status(id).task().state());
        assertTrue(cli("", "status", UUID.randomUUID().toString()).err.contains("unknown task"));
    }

    @Test
    void defaultWorkerHoldsOneSlotAndSigtermCleansUpWithoutClaimingBacklog() throws Exception {
        UUID first = submit("block-first");
        UUID later = submit("block-later");
        Process worker = worker("30");
        try {
            long pid = awaitPid("block-first");
            assertEquals(RUNNING, queue.status(first).task().state());
            assertEquals(QUEUED, queue.status(later).task().state());
            stop(worker);
            assertExited(pid);
            var status = queue.status(first);
            assertEquals(INTERRUPTED, status.task().state());
            assertEquals("WORKER_STOPPED", status.audit().getLast().reason());
            assertEquals(QUEUED, queue.status(later).task().state());
            assertFalse(Files.exists(marker("block-later")));
        } finally {
            ensureStopped(worker);
        }
    }

    @Test
    void workerHonorsTwoSlotsCancellationAndExclusiveOwnership() throws Exception {
        UUID never = submit("block-never");
        assertEquals(0, cli("", "cancel", never.toString()).code);
        UUID first = submit("block-first");
        UUID second = submit("block-second");
        UUID later = submit("third success");
        Process worker = worker("30", "2");
        try {
            long firstPid = awaitPid("block-first");
            long secondPid = awaitPid("block-second");
            assertNotEquals(firstPid, secondPid);
            assertEquals(RUNNING, queue.status(first).task().state());
            assertEquals(RUNNING, queue.status(second).task().state());
            assertEquals(QUEUED, queue.status(later).task().state());
            assertCompetitorRejected();
            var cancellation = JSON.readTree(cli("", "cancel", first.toString()).out);
            assertEquals(CANCEL_REQUESTED.name(), cancellation.path("state").stringValue());
            var cancelled = await(first, CANCELLED);
            assertNull(cancelled.result());
            assertEquals(List.of(QUEUED, RUNNING, CANCEL_REQUESTED, CANCELLED), auditStates(cancelled));
            assertExited(firstPid);
            assertEquals("third success", Objects.requireNonNull(await(later, SUCCEEDED).result()).path("text").path(0).stringValue());
            assertFalse(Files.exists(marker("block-never")));
            assertEquals(List.of(QUEUED, CANCELLED), auditStates(queue.status(never)));
            assertEquals(RUNNING, queue.status(second).task().state());
            stop(worker);
            assertExited(secondPid);
        } finally {
            ensureStopped(worker);
        }
    }

    @Test
    void interruptingForegroundWorkerReturns130AfterFinishingOwnedAttempts() throws Exception {
        UUID cancelled = submit("block-cancel");
        UUID stopping = submit("block-stop");
        UUID later = submit("after cancellation");
        var args = new String[]{"worker", "run", dir.toString(), pi.toString(), "30", "2"};
        var env = Map.of("PI_BRIDGE_AGENT_DIR", config.toString());
        var diagnostics = new ByteArrayOutputStream();
        var err = new PrintStream(diagnostics, true, StandardCharsets.UTF_8);
        var input = new ByteArrayInputStream(new byte[0]);
        var exit = new FutureTask<>(() -> PiBridge.run(args, env, input, System.out, err));
        Thread driver = Thread.ofPlatform().daemon().start(exit);
        try {
            long firstPid = awaitPid("block-cancel");
            long secondPid = awaitPid("block-stop");
            assertEquals(CANCEL_REQUESTED, queue.cancel(cancelled).state());
            await(cancelled, CANCELLED);
            assertExited(firstPid);
            await(later, SUCCEEDED);
            driver.interrupt();
            assertEquals(130, exit.get(6, TimeUnit.SECONDS));
            assertEquals(INTERRUPTED, queue.status(stopping).task().state());
            assertExited(secondPid);
            assertEquals("", diagnostics.toString(StandardCharsets.UTF_8));
        } finally {
            driver.interrupt();
            assertTrue(driver.join(Duration.ofSeconds(8)));
        }
    }

    @Test
    void concurrentFirstLockAcquisitionsKeepTheWinnerExclusiveAcrossProcesses() throws Exception {
        var gate = new CyclicBarrier(2);
        Callable<Optional<QueueDatabase.WorkerLock>> contender = () -> {
            var db = new QueueDatabase(dir);
            gate.await();
            try {
                return Optional.of(db.lockWorker());
            } catch (TaskQueue.Refusal error) {
                assertEquals(WORKER_LOCKED, error.kind);
                return Optional.empty();
            }
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(contender);
            var second = pool.submit(contender);
            try (var a = first.get(5, TimeUnit.SECONDS).orElse(null); var b = second.get(5, TimeUnit.SECONDS).orElse(null)) {
                assertTrue((a != null) != (b != null));
                assertCompetitorRejected();
            }
        }
    }

    @Test
    void killingWorkerReleasesLockAndRestartDoesNotReplayUncertainExecution() throws Exception {
        UUID orphan = submit("block-crash");
        UUID backlog = submit("queued through crash");
        Process worker = worker("30");
        long oldPid;
        try {
            oldPid = awaitPid("block-crash");
            assertEquals(QUEUED, queue.status(backlog).task().state());
            worker.destroyForcibly();
            assertTrue(worker.waitFor(6, TimeUnit.SECONDS));
            assertEquals(RUNNING, queue.status(orphan).task().state());
        } finally {
            ensureStopped(worker);
        }
        try {
            Process restarted = worker("30");
            try {
                var recovered = await(orphan, INTERRUPTED);
                assertEquals("WORKER_RESTARTED", recovered.audit().getLast().reason());
                assertEquals(List.of(QUEUED, RUNNING, INTERRUPTED), auditStates(recovered));
                var completed = await(backlog, SUCCEEDED);
                assertEquals("queued through crash", Objects.requireNonNull(completed.result()).path("text").path(0).stringValue());
                assertEquals(oldPid, Long.parseLong(Files.readString(marker("block-crash"))));
                assertEquals(INTERRUPTED, queue.status(orphan).task().state());
                stop(restarted);
            } finally {
                ensureStopped(restarted);
            }
        } finally {
            // Hard kills cannot supervise the child. The fixture exits on pipe EOF, but reap/kill best effort here.
            ProcessHandle.of(oldPid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void failedAndTimedOutAttemptsAreAuditedAndDoNotBlockNextTask() throws Exception {
        UUID failed = submit("test-failure");
        UUID timedOut = submit("test-timeout");
        UUID tooLarge = submit("test-output-limit");
        UUID next = submit("success");
        Process worker = worker("2");
        try {
            assertEquals("RUN_FAILED", await(failed, FAILED).audit().getLast().reason());
            var timeout = await(timedOut, FAILED);
            assertEquals("TIMEOUT", timeout.audit().getLast().reason());
            assertEquals(List.of(QUEUED, RUNNING, FAILED), auditStates(timeout));
            assertNull(timeout.result());
            var limited = await(tooLarge, FAILED);
            assertEquals("OUTPUT_LIMIT", limited.audit().getLast().reason());
            assertNull(limited.result());
            var success = await(next, SUCCEEDED);
            assertEquals("success", Objects.requireNonNull(success.result()).path("text").path(0).stringValue());
            var shown = cli("", "status", next.toString());
            assertEquals(0, shown.code);
            assertEquals("success", JSON.readTree(shown.out).path("result").path("text").path(0).stringValue());
            stop(worker);
            assertFalse(new String(worker.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).contains("SYNTHETIC_SENSITIVE_MARKER"));
        } finally {
            ensureStopped(worker);
        }
    }

    private UUID submit(String prompt) throws Exception {
        return queue.submit("fixture-" + UUID.randomUUID(), null, prompt).id();
    }

    private static List<TaskQueue.State> auditStates(TaskQueue.Status status) {
        return status.audit().stream().map(TaskQueue.Event::to).toList();
    }

    private TaskQueue.Status await(UUID id, TaskQueue.State expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        TaskQueue.Status status;
        do {
            status = queue.status(id);
            if (status.task().state() == expected) {
                return status;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, status.task().state());
        return status;
    }

    private Path marker(String job) {
        return config.resolve(job + ".pid");
    }

    private long awaitPid(String job) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(marker(job))) {
                return Long.parseLong(Files.readString(marker(job)));
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Synthetic launch did not produce a PID marker for " + job);
    }

    private Process worker(String... options) throws Exception {
        var args = new ArrayList<>(List.of(javaBin(), "--enable-native-access=ALL-UNNAMED", "-cp", classPath(), PiBridge.class.getName()));
        args.addAll(List.of("worker", "run", dir.toString(), pi.toString()));
        args.addAll(List.of(options));
        var pb = new ProcessBuilder(args);
        pb.environment().put("PI_BRIDGE_AGENT_DIR", config.toString());
        pb.environment().put("SYNTHETIC_PARENT_SECRET", "SYNTHETIC_SENSITIVE_MARKER");
        return pb.start();
    }

    private void assertCompetitorRejected() throws Exception {
        Process competitor = worker("30", "2");
        try {
            assertTrue(competitor.waitFor(6, TimeUnit.SECONDS));
            assertEquals(1, competitor.exitValue());
            assertTrue(new String(competitor.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).contains("another worker"));
        } finally {
            ensureStopped(competitor);
        }
    }

    private static void stop(Process process) throws Exception {
        assertTrue(process.toHandle().destroy());
        assertTrue(process.waitFor(8, TimeUnit.SECONDS));
    }

    private static void ensureStopped(Process worker) throws Exception {
        if (worker.isAlive()) {
            worker.destroy();
            if (!worker.waitFor(7, TimeUnit.SECONDS)) {
                worker.destroyForcibly();
                assertTrue(worker.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    private Result cli(String input, String command, String... args) {
        return cli(input.getBytes(StandardCharsets.UTF_8), command, args);
    }

    private Result cli(byte[] input, String command, String... args) {
        var argv = new ArrayList<>("worker".equals(command) ? List.of("worker", "run", dir.toString()) : List.of(command, dir.toString()));
        argv.addAll(List.of(args));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var stdout = new PrintStream(out, true, StandardCharsets.UTF_8);
        var stderr = new PrintStream(err, true, StandardCharsets.UTF_8);
        int code = PiBridge.run(argv.toArray(String[]::new), Map.of(), new ByteArrayInputStream(input), stdout, stderr);
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private record Result(int code, String out, String err) {
    }
}
