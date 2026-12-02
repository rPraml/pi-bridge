package dev.praml.pibridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.KEY_CONFLICT;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.NOT_RETRYABLE;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.QUEUE_FULL;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.SCHEMA;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.UNKNOWN_TASK;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.WORKER_LOCKED;
import static dev.praml.pibridge.TaskQueue.Refusal.Kind.WORKER_MODE;
import static dev.praml.pibridge.TaskQueue.State.CANCELLED;
import static dev.praml.pibridge.TaskQueue.State.CANCEL_REQUESTED;
import static dev.praml.pibridge.TaskQueue.State.FAILED;
import static dev.praml.pibridge.TaskQueue.State.INTERRUPTED;
import static dev.praml.pibridge.TaskQueue.State.QUEUED;
import static dev.praml.pibridge.TaskQueue.State.RUNNING;
import static dev.praml.pibridge.TaskQueue.State.SUCCEEDED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
class TaskQueueTest {
    @TempDir
    Path temp;
    private QueueDatabase database;
    private TaskQueue queue;

    @BeforeEach
    void prepare() throws Exception {
        database = new QueueDatabase(temp.resolve("queue space ?#%é"));
        queue = new TaskQueue(database);
    }

    @Test
    void migratesAndReopensWithoutDuplicatesAndRejectsNewerSchema() throws Exception {
        assertTrue(Files.size(temp.resolve("queue space ?#%é").resolve(QueueDatabase.DB_NAME)) > 0);
        assertEquals(9, scalar(database, "PRAGMA user_version"));
        var submitted = queue.submit("key", null, "synthetic");
        var reopened = new TaskQueue(new QueueDatabase(temp.resolve("queue space ?#%é")));
        assertEquals(submitted, reopened.status(submitted.id()).task());
        assertEquals(List.of(QUEUED), states(submitted.id()));
        sql(database, "PRAGMA user_version = 10");
        assertEquals(SCHEMA, assertThrows(TaskQueue.Refusal.class, () -> new TaskQueue(database)).kind);
        assertEquals(10, scalar(database, "PRAGMA user_version"));
    }

    @Test
    void upgradesVersionEightWithoutReclassifyingSupervisedCheckpoints() throws Exception {
        var claim = githubClaim();
        queue.transaction(true, c -> {
            QuotaState.start(c, claim.id(), new QuotaState.Plan("slot", "group", "fixture/demo", 7, "digest", "scope"));
            return null;
        });
        sql(database, "ALTER TABLE quota_task DROP COLUMN automatic");
        sql(database, "PRAGMA user_version = 8");
        queue = new TaskQueue(database);
        assertEquals(9, scalar(database, "PRAGMA user_version"));
        assertEquals(0, scalar(database, "SELECT automatic FROM quota_task"));
    }

    @Test
    void verifierTailIsOptInAndOnlyStoredForFailedGithubVerification() throws Exception {
        dropCheckpointColumns();
        sql(database, "ALTER TABLE tasks DROP COLUMN verification_output");
        sql(database, "PRAGMA user_version = 4");
        var reopened = new TaskQueue(database);
        var tail = TaskQueue.Outcome.verificationFailure("GITHUB_TEST", "synthetic output".getBytes(StandardCharsets.UTF_8));

        var failed = reopened.transaction(true, connection -> TaskQueue.claimGithub(connection, "owner", "synthetic"));
        assertTrue(reopened.finish(failed, tail, false));
        assertNull(reopened.status(failed.id()).verificationOutput());
        assertEquals("synthetic output", new TaskQueue(database).status(failed.id(), true).verificationOutput());

        var cancelled = reopened.transaction(true, connection -> TaskQueue.claimGithub(connection, "owner", "synthetic"));
        reopened.cancel(cancelled.id());
        assertTrue(reopened.finish(cancelled, tail, false));
        assertNull(reopened.status(cancelled.id(), true).verificationOutput());
    }

    @Test
    void upgradesVersionFiveAndPersistsPrivateFailureCheckpoint() throws Exception {
        var previous = githubClaim();
        assertTrue(queue.finish(previous, TaskQueue.Outcome.verificationFailure("GITHUB_TEST", new byte[]{'x'}), false));
        dropCheckpointColumns();
        sql(database, "PRAGMA user_version = 5");
        queue = new TaskQueue(database);
        assertEquals(9, scalar(database, "PRAGMA user_version"));
        assertEquals("x", queue.status(previous.id(), true).verificationOutput());
        assertNull(queue.status(previous.id(), false, true).executionCheckpoint());

        var claim = githubClaim();
        byte[] patch = {0, 1, (byte) 0xff};
        var diagnostics = JSON.createObjectNode().put("syntheticFrames", 2);
        var failure = TaskQueue.Outcome.executionFailure("EXECUTION_BUDGET", true, patch, diagnostics);
        patch[1] = 9;
        diagnostics.put("syntheticFrames", 9);
        assertTrue(queue.finish(claim, failure, false));

        var reopened = new TaskQueue(database);
        assertEquals(FAILED, reopened.cancel(claim.id()).state());
        assertNull(reopened.status(claim.id()).executionCheckpoint());
        assertNull(reopened.status(claim.id(), true).executionCheckpoint());
        var saved = reopened.status(claim.id(), false, true);
        assertNull(saved.result());
        assertEquals("EXECUTION_BUDGET_CLEANUP_FAILED", saved.audit().getLast().reason());
        assertEquals(FAILED, saved.audit().getLast().to());
        var checkpoint = Objects.requireNonNull(saved.executionCheckpoint());
        assertArrayEquals(new byte[]{0, 1, (byte) 0xff}, Base64.getDecoder().decode(checkpoint.patchBase64()));
        assertEquals(JSON.createObjectNode().put("syntheticFrames", 2), checkpoint.diagnostics());

        assertFalse(cli("status", claim.id().toString()).has("executionCheckpoint"));
        assertFalse(cli("status", claim.id().toString(), "--verification-output").has("executionCheckpoint"));
        assertFalse(cli("list").get(0).has("executionCheckpoint"));
        var explicit = cli("status", claim.id().toString(), "--execution-checkpoint");
        assertFalse(explicit.has("verificationOutput"));
        assertEquals(checkpoint.patchBase64(), explicit.path("executionCheckpoint").path("patchBase64").stringValue());
        assertEquals(checkpoint.diagnostics(), explicit.path("executionCheckpoint").path("diagnostics"));
    }

    @Test
    void checkpointBoundsAreIndependentAndDoNotTruncateArtifacts() throws Exception {
        var diagnosticsOnly = githubClaim();
        var exact = JSON.getNodeFactory().stringNode("x".repeat(TaskQueue.EXECUTION_DIAGNOSTICS_LIMIT - 2));
        var tooLarge = new byte[TaskQueue.EXECUTION_PATCH_LIMIT + 1];
        assertTrue(queue.finish(diagnosticsOnly, TaskQueue.Outcome.executionFailure("BUDGET", false, tooLarge, exact), false));
        var diagnosticCheckpoint = Objects.requireNonNull(queue.status(diagnosticsOnly.id(), false, true).executionCheckpoint());
        assertNull(diagnosticCheckpoint.patchBase64());
        assertEquals(exact, diagnosticCheckpoint.diagnostics());

        var patchOnly = githubClaim();
        var patch = new byte[TaskQueue.EXECUTION_PATCH_LIMIT];
        var oversized = JSON.getNodeFactory().stringNode("x".repeat(TaskQueue.EXECUTION_DIAGNOSTICS_LIMIT - 1));
        assertTrue(queue.finish(patchOnly, TaskQueue.Outcome.executionFailure("BUDGET", false, patch, oversized), false));
        var patchCheckpoint = Objects.requireNonNull(queue.status(patchOnly.id(), false, true).executionCheckpoint());
        assertArrayEquals(patch, Base64.getDecoder().decode(patchCheckpoint.patchBase64()));
        assertNull(patchCheckpoint.diagnostics());
    }

    @Test
    void checkpointIsDiscardedOnCancellationShutdownAndStaleCompletion() throws Exception {
        var failure = TaskQueue.Outcome.executionFailure("BUDGET", false, new byte[]{1}, JSON.createObjectNode());
        var cancelled = githubClaim();
        assertEquals(CANCEL_REQUESTED, queue.cancel(cancelled.id()).state());
        assertTrue(queue.finish(cancelled, failure, false));
        assertEquals(List.of(RUNNING, CANCEL_REQUESTED, CANCELLED), states(cancelled.id()));
        assertNull(queue.status(cancelled.id(), false, true).executionCheckpoint());
        assertTrue(cli("status", cancelled.id().toString(), "--execution-checkpoint").path("executionCheckpoint").isNull());

        var stopping = githubClaim();
        assertTrue(queue.finish(stopping, failure, true));
        assertEquals(List.of(RUNNING, INTERRUPTED), states(stopping.id()));
        assertNull(queue.status(stopping.id(), false, true).executionCheckpoint());

        var stale = githubClaim();
        assertFalse(queue.finish(new TaskQueue.Claim(stale.id(), "wrong generation", stale.prompt()), failure, false));
        assertEquals(List.of(RUNNING), states(stale.id()));
        queue.recover();
        assertFalse(queue.finish(stale, failure, false));
        assertEquals(List.of(RUNNING, INTERRUPTED), states(stale.id()));
        assertNull(queue.status(stale.id(), false, true).executionCheckpoint());
    }

    @Test
    void checkpointWriteFailureRollsBackFailedStateAndAudit() throws Exception {
        var claim = githubClaim();
        sql(database, """
                CREATE TRIGGER refuse_checkpoint BEFORE UPDATE OF execution_patch ON tasks
                BEGIN SELECT RAISE(ABORT, 'fixture'); END
                """);
        var failure = TaskQueue.Outcome.executionFailure("BUDGET", false, new byte[]{1}, JSON.createObjectNode());
        assertThrows(SQLException.class, () -> queue.finish(claim, failure, false));
        assertEquals(RUNNING, queue.status(claim.id()).task().state());
        assertEquals(List.of(RUNNING), states(claim.id()));
        assertNull(queue.status(claim.id(), false, true).executionCheckpoint());
    }

    @Test
    void githubPublicationFenceIsDurableAndWinsOrLosesCancellation() throws Exception {
        var proposal = new TaskQueue.Publication(50, "fixture/demo", 7, 88, "main", "a".repeat(40), "b".repeat(40));
        var cancelled = queue.transaction(true, connection -> TaskQueue.claimGithub(connection, "owner", "synthetic"));
        assertEquals(TaskQueue.State.CANCEL_REQUESTED, queue.cancel(cancelled.id()).state());
        assertFalse(queue.beginPublication(cancelled, proposal));
        assertNull(queue.publication(cancelled.id()));

        var running = queue.transaction(true, connection -> TaskQueue.claimGithub(connection, "owner", "synthetic"));
        assertTrue(queue.beginPublication(running, proposal));
        assertEquals(RUNNING, queue.cancel(running.id()).state());
        queue.recover();
        assertEquals(INTERRUPTED, queue.status(running.id()).task().state());
        assertEquals(proposal, queue.publication(running.id()));
    }

    @Test
    void upgradesVersionOneAndPinsDockerRecoveryToDaemonAndSocket() throws Exception {
        var submitted = queue.submit("v1", null, "synthetic");
        dropCheckpointColumns();
        sql(database, "ALTER TABLE tasks DROP COLUMN verification_output");
        sql(database, "DROP TABLE github_publication");
        var tables = List.of("github_revision", "github_thread", "github_repository", "github_audit", "github_binding", "docker_worker");
        for (String table : tables) {
            sql(database, "DROP TABLE " + table);
        }
        sql(database, "ALTER TABLE tasks DROP COLUMN github");
        sql(database, "PRAGMA user_version = 1");

        var reopened = new TaskQueue(database);
        assertEquals(submitted, reopened.status(submitted.id()).task());
        assertNull(reopened.dockerScope(null));
        var endpoint = new TaskQueue.DockerEndpoint("test-engine", "/run/test.sock");
        UUID scope = reopened.dockerScope(endpoint);
        assertTrue(scope != null);
        assertEquals(scope, new TaskQueue(database).dockerScope(endpoint));
        assertEquals(WORKER_MODE, assertThrows(TaskQueue.Refusal.class, () -> reopened.dockerScope(null)).kind);
        var otherEngine = new TaskQueue.DockerEndpoint("other-engine", "/run/test.sock");
        var otherSocket = new TaskQueue.DockerEndpoint("test-engine", "/run/other.sock");
        assertEquals(WORKER_MODE, assertThrows(TaskQueue.Refusal.class, () -> reopened.dockerScope(otherEngine)).kind);
        assertEquals(WORKER_MODE, assertThrows(TaskQueue.Refusal.class, () -> reopened.dockerScope(otherSocket)).kind);
    }

    @Test
    void concurrentFirstOpensApplyTheMigrationOnce() throws Exception {
        Path fresh = temp.resolve("concurrent open");
        var jobs = new ArrayList<Callable<TaskQueue.Task>>();
        for (int i = 0; i < 8; i++) {
            jobs.add(() -> new TaskQueue(new QueueDatabase(fresh)).submit("one", null, "synthetic"));
        }
        var results = together(jobs);
        assertEquals(1, new HashSet<>(results).size());
        var reopened = new QueueDatabase(fresh);
        assertEquals(9, scalar(reopened, "PRAGMA user_version"));
        assertEquals(1, scalar(reopened, "SELECT count(*) FROM audit"));
    }

    @Test
    void failedMigrationRollsBackDdlAndVersion() throws Exception {
        var other = new QueueDatabase(temp.resolve("partial"));
        sql(other, "CREATE TABLE audit (unexpected TEXT)");
        assertThrows(SQLException.class, () -> new TaskQueue(other));
        assertEquals(0, scalar(other, "PRAGMA user_version"));
        assertEquals(0, scalar(other, "SELECT count(*) FROM sqlite_schema WHERE name = 'tasks'"));
    }

    @Test
    void concurrentSubmissionsDeduplicateAndConflictWithoutWritingAudit() throws Exception {
        String prompt = "line one\n🐈\u0000line two";
        var jobs = new ArrayList<Callable<TaskQueue.Task>>();
        for (int i = 0; i < 8; i++) {
            jobs.add(() -> queue.submit("caller:1", null, prompt));
        }
        var results = together(jobs);
        assertEquals(1, new HashSet<>(results).size());
        UUID id = results.getFirst().id();
        assertEquals(KEY_CONFLICT, assertThrows(TaskQueue.Refusal.class, () -> queue.submit("caller:1", null, "changed")).kind);
        assertEquals(List.of(QUEUED), states(id));
        assertEquals(prompt, claimed("owner").prompt());
    }

    @Test
    void concurrentClaimsNeverReturnTheSameTaskOrSkipQueuedWork() throws Exception {
        Set<UUID> expected = new HashSet<>();
        for (int i = 0; i < 24; i++) {
            expected.add(queue.submit("job-" + i, null, "synthetic").id());
        }
        var jobs = new ArrayList<Callable<List<UUID>>>();
        for (int i = 0; i < 6; i++) {
            String owner = "worker-" + i;
            jobs.add(() -> {
                var claimed = new ArrayList<UUID>();
                for (var claim = queue.claim(owner); claim != null; claim = queue.claim(owner)) {
                    claimed.add(claim.id());
                }
                return claimed;
            });
        }
        var results = together(jobs).stream().flatMap(List::stream).toList();
        assertEquals(expected.size(), results.size());
        assertEquals(expected, new HashSet<>(results));
        for (UUID id : results) {
            assertEquals(List.of(QUEUED, RUNNING), states(id));
        }
    }

    @Test
    void concurrentCancelAndCompletionResolveWithoutResurrection() throws Exception {
        for (int i = 0; i < 12; i++) {
            UUID id = queue.submit("race-" + i, null, "synthetic").id();
            var claim = claimed("owner");
            Callable<Boolean> finish = () -> queue.finish(claim, success(), false);
            Callable<Boolean> cancel = () -> queue.cancel(id).state() == CANCEL_REQUESTED;
            var results = together(List.of(finish, cancel));
            assertTrue(results.getFirst());
            var status = queue.status(id);
            if (results.getLast()) {
                assertEquals(CANCELLED, status.task().state());
                assertNull(status.result());
                assertEquals(List.of(QUEUED, RUNNING, CANCEL_REQUESTED, CANCELLED), states(id));
            } else {
                assertEquals(SUCCEEDED, status.task().state());
                assertEquals("synthetic result", Objects.requireNonNull(status.result()).stringValue());
                assertEquals(List.of(QUEUED, RUNNING, SUCCEEDED), states(id));
            }
            assertFalse(queue.finish(claim, success(), false));
        }
    }

    @Test
    void cancelBeforeClaimIsTerminalAndASecondCancelIsANoOp() throws Exception {
        UUID id = queue.submit("cancel", null, "synthetic").id();
        var cancelled = queue.cancel(id);
        assertEquals(CANCELLED, cancelled.state());
        assertEquals(cancelled, queue.cancel(id));
        assertNull(queue.claim("owner"));
        assertEquals(List.of(QUEUED, CANCELLED), states(id));
        assertEquals(UNKNOWN_TASK, assertThrows(TaskQueue.Refusal.class, () -> queue.cancel(UUID.randomUUID())).kind);
    }

    @Test
    void restartFencesStaleResultsAndOnlyExplicitRetryCreatesLineage() throws Exception {
        var running = queue.submit("running", null, "original prompt");
        var cancelling = queue.submit("cancelling", null, "cancel prompt");
        var queued = queue.submit("queued", null, "pending prompt");
        var old = claimed("prior");
        var oldCancelled = claimed("prior");
        assertFalse(queue.finish(new TaskQueue.Claim(old.id(), "not-owner", old.prompt()), success(), false));
        queue.cancel(cancelling.id());
        assertEquals(NOT_RETRYABLE, assertThrows(TaskQueue.Refusal.class, () -> queue.submit("too-soon", running.id(), null)).kind);
        try (var lock = database.lockWorker()) {
            assertTrue(lock.channel().isOpen());
            assertEquals(WORKER_LOCKED, assertThrows(TaskQueue.Refusal.class, database::lockWorker).kind);
            var reopened = new TaskQueue(database);
            reopened.recover();
            reopened.recover();
        }
        assertEquals(List.of(QUEUED, RUNNING, INTERRUPTED), states(running.id()));
        assertEquals(List.of(QUEUED, RUNNING, CANCEL_REQUESTED, INTERRUPTED), states(cancelling.id()));
        assertEquals(List.of(QUEUED), states(queued.id()));
        assertFalse(queue.finish(old, success(), false));
        assertFalse(queue.finish(oldCancelled, success(), false));
        assertEquals(queued.id(), claimed("replacement").id());
        assertNull(queue.claim("replacement"));
        var retry = queue.submit("retry", running.id(), null);
        assertNotEquals(running.id(), retry.id());
        assertEquals(running.id(), retry.retryOf());
        assertEquals(retry, queue.submit("retry", running.id(), null));
        assertEquals(KEY_CONFLICT, assertThrows(TaskQueue.Refusal.class, () -> queue.submit("retry", null, "original prompt")).kind);
        assertEquals("original prompt", claimed("replacement").prompt());
        assertEquals(INTERRUPTED, queue.status(running.id()).task().state());
    }

    @Test
    void auditFailureRollsBackSubmissionClaimAndFinish() throws Exception {
        sql(database, "CREATE TRIGGER refuse_audit BEFORE INSERT ON audit BEGIN SELECT RAISE(ABORT, 'fixture'); END");
        assertThrows(SQLException.class, () -> queue.submit("rollback", null, "marker"));
        assertTrue(queue.list(null).isEmpty());
        sql(database, "DROP TRIGGER refuse_audit");
        UUID id = queue.submit("rollback", null, "marker").id();
        sql(database, """
                CREATE TRIGGER refuse_claim BEFORE INSERT ON audit WHEN NEW.to_state = 'RUNNING'
                BEGIN SELECT RAISE(ABORT, 'fixture'); END
                """);
        assertThrows(SQLException.class, () -> queue.claim("owner"));
        assertEquals(QUEUED, queue.status(id).task().state());
        assertEquals(List.of(QUEUED), states(id));
        sql(database, "DROP TRIGGER refuse_claim");
        var claim = claimed("owner");
        sql(database, """
                CREATE TRIGGER refuse_finish BEFORE INSERT ON audit WHEN NEW.to_state = 'SUCCEEDED'
                BEGIN SELECT RAISE(ABORT, 'fixture'); END
                """);
        assertThrows(SQLException.class, () -> queue.finish(claim, success(), false));
        assertEquals(RUNNING, queue.status(id).task().state());
        assertNull(queue.status(id).result());
        assertEquals(List.of(QUEUED, RUNNING), states(id));
    }

    @Test
    void contentionHasABoundedBusyWait() throws Exception {
        try (var connection = database.connect(); var lock = connection.createStatement()) {
            lock.executeUpdate("BEGIN IMMEDIATE");
            long started = System.nanoTime();
            assertEquals(5, assertThrows(SQLException.class, () -> queue.claim("owner")).getErrorCode());
            var wait = Duration.ofNanos(System.nanoTime() - started);
            assertTrue(wait.compareTo(Duration.ofMillis(750)) >= 0, wait.toString());
            assertTrue(wait.compareTo(Duration.ofSeconds(4)) < 0, wait.toString());
            lock.executeUpdate("ROLLBACK");
        }
        assertNull(queue.claim("owner"));
    }

    @Test
    void interruptDuringContendedClaimLeavesTaskQueued() throws Exception {
        UUID id = queue.submit("waiting", null, "synthetic").id();
        try (var connection = database.connect(); var lock = connection.createStatement()) {
            lock.executeUpdate("BEGIN IMMEDIATE");
            var claim = new FutureTask<>(() -> queue.claim("stopping worker"));
            Thread worker = Thread.ofPlatform().daemon().start(claim);
            long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            boolean inNativeWait = false;
            while (worker.isAlive() && System.nanoTime() < deadline && !inNativeWait) {
                for (var frame : worker.getStackTrace()) {
                    if (frame.getClassName().equals("org.sqlite.core.NativeDB") && frame.getMethodName().equals("_exec")) {
                        inNativeWait = true;
                        break;
                    }
                }
                Thread.sleep(5);
            }
            assertTrue(inNativeWait, "worker should be waiting for SQLite's write lock");
            worker.interrupt();
            lock.executeUpdate("COMMIT");
            assertNull(claim.get(4, TimeUnit.SECONDS));
        }
        assertEquals(List.of(QUEUED), states(id));
    }

    @Test
    void capacityAndListPagesRemainBounded() throws Exception {
        var oldest = queue.submit("first", null, "synthetic");
        for (int i = 1; i < TaskQueue.TASK_LIMIT; i++) {
            queue.submit("job-" + i, null, "synthetic");
        }
        assertEquals(QUEUE_FULL, assertThrows(TaskQueue.Refusal.class, () -> queue.submit("overflow", null, "synthetic")).kind);
        assertEquals(oldest, queue.submit("first", null, "synthetic"));
        var seen = new ArrayList<TaskQueue.Task>();
        UUID before = null;
        for (var page = queue.list(before); !page.isEmpty(); page = queue.list(before)) {
            assertEquals(TaskQueue.PAGE_SIZE, page.size());
            seen.addAll(page);
            before = page.getLast().id();
        }
        assertEquals(TaskQueue.TASK_LIMIT, new HashSet<>(seen).size());
        assertEquals(oldest, seen.getLast());
    }

    @Test
    void privatePathsRejectLinksAndPublicPermissions() throws Exception {
        Path publicDir = Files.createDirectory(temp.resolve("public"));
        Files.setPosixFilePermissions(publicDir, PosixFilePermissions.fromString("rwxr-x---"));
        assertThrows(IOException.class, () -> new QueueDatabase(publicDir));
        Path actual = temp.resolve("queue space ?#%é");
        Path symlink = Files.createSymbolicLink(temp.resolve("alias"), actual);
        assertThrows(IOException.class, () -> new QueueDatabase(symlink));
        assertThrows(IOException.class, () -> new QueueDatabase(symlink.resolve("nested")));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(actual)));
        Path db = actual.resolve(QueueDatabase.DB_NAME);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(db)));
        Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(IOException.class, () -> new QueueDatabase(actual));
        var ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Path withLink = Files.createDirectory(temp.resolve("with-link"), ownerOnly);
        Files.createSymbolicLink(withLink.resolve(QueueDatabase.DB_NAME), db);
        assertThrows(IOException.class, () -> new QueueDatabase(withLink));
    }

    @Test
    void hardLinkedLockAndDatabaseAreRejectedBeforeOpening() throws Exception {
        Path other = temp.resolve("other");
        var otherDb = new QueueDatabase(other);
        Path actual = temp.resolve("queue space ?#%é");
        try (var lock = database.lockWorker()) {
            assertTrue(lock.channel().isOpen());
            Path alias = Files.createLink(other.resolve("worker.lock"), actual.resolve("worker.lock"));
            try {
                assertThrows(IOException.class, otherDb::lockWorker);
                assertThrows(IOException.class, () -> new QueueDatabase(other));
            } finally {
                Files.delete(alias);
            }
            assertEquals(WORKER_LOCKED, assertThrows(TaskQueue.Refusal.class, database::lockWorker).kind);
        }
        Path otherFile = other.resolve(QueueDatabase.DB_NAME);
        Files.delete(otherFile);
        Files.createLink(otherFile, actual.resolve(QueueDatabase.DB_NAME));
        assertThrows(IOException.class, () -> new QueueDatabase(other));
    }

    private void dropCheckpointColumns() throws SQLException {
        sql(database, "DROP TABLE github_automatic");
        sql(database, "DROP TABLE quota_group");
        sql(database, "DROP TABLE quota_task");
        sql(database, "ALTER TABLE tasks DROP COLUMN quota_phase");
        sql(database, "ALTER TABLE tasks DROP COLUMN execution_patch");
        sql(database, "ALTER TABLE tasks DROP COLUMN execution_diagnostics");
    }

    private TaskQueue.Claim githubClaim() throws Exception {
        return queue.transaction(true, connection -> TaskQueue.claimGithub(connection, "owner", "synthetic"));
    }

    private JsonNode cli(String command, String... options) {
        var args = new ArrayList<>(List.of(command, temp.resolve("queue space ?#%é").toString()));
        args.addAll(List.of(options));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var stdout = new PrintStream(out, true, StandardCharsets.UTF_8);
        var stderr = new PrintStream(err, true, StandardCharsets.UTF_8);
        int exit = QueueCli.run(args.toArray(String[]::new), Map.of(), InputStream.nullInputStream(), stdout, stderr);
        assertEquals(0, exit, () -> err.toString(StandardCharsets.UTF_8));
        assertEquals(0, err.size());
        return JSON.readTree(out.toByteArray());
    }

    private TaskQueue.Claim claimed(String owner) throws Exception {
        return Objects.requireNonNull(queue.claim(owner));
    }

    private List<TaskQueue.State> states(UUID id) throws Exception {
        return queue.status(id).audit().stream().map(TaskQueue.Event::to).toList();
    }

    private static TaskQueue.Outcome success() {
        return TaskQueue.Outcome.success(JSON.getNodeFactory().stringNode("synthetic result"));
    }

    private static void sql(QueueDatabase database, String statement) throws SQLException {
        try (var connection = database.connect(); var stmt = connection.createStatement()) {
            stmt.executeUpdate(statement);
        }
    }

    private static int scalar(QueueDatabase database, String query) throws SQLException {
        try (var connection = database.connect(); var stmt = connection.createStatement(); var rows = stmt.executeQuery(query)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static <T> List<T> together(List<Callable<T>> jobs) throws Exception {
        var gate = new CyclicBarrier(jobs.size());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = jobs.stream().map(job -> pool.submit(() -> {
                gate.await();
                return job.call();
            })).toList();
            var results = new ArrayList<T>();
            for (var future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
