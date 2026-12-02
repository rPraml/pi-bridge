package dev.praml.pibridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.PiRpc.JSON;

/**
 * The only writer of task state. All task transitions include an audit insert before commit.
 */
final class TaskQueue {
    static final int TASK_LIMIT = 1_000;
    static final int PAGE_SIZE = 100;
    static final int RESULT_LIMIT = 256 * 1024;
    static final int VERIFICATION_OUTPUT_LIMIT = 64 * 1024;
    static final int EXECUTION_PATCH_LIMIT = 1024 * 1024;
    static final int EXECUTION_DIAGNOSTICS_LIMIT = 16 * 1024;
    private static final int SCHEMA_VERSION = 9;
    // Older schemas constrain the coarse execution state. The quota phase extends only INTERRUPTED.
    private static final String COLUMNS = "id, retry_of, coalesce(quota_phase, state) AS state, created_at, updated_at";

    enum State {
        QUEUED, RUNNING, CANCEL_REQUESTED, SUCCEEDED, FAILED, CANCELLED, INTERRUPTED, WAITING_QUOTA, PAUSED_RECOVERY;

        @Nullable String quotaPhase() {
            return this == WAITING_QUOTA || this == PAUSED_RECOVERY ? name() : null;
        }

        String stored() {
            return quotaPhase() == null ? name() : INTERRUPTED.name();
        }

        boolean retryable() {
            return this == FAILED || this == CANCELLED || this == INTERRUPTED;
        }
    }

    record Task(UUID id, @Nullable UUID retryOf, State state, String createdAt, String updatedAt) {
    }

    record Event(@Nullable State from, State to, String reason, String at) {
    }

    record Status(Task task, @Nullable JsonNode result, List<Event> audit, @Nullable String verificationOutput,
                  @Nullable ExecutionCheckpoint executionCheckpoint, @Nullable JsonNode quota) {
    }

    record ExecutionCheckpoint(@Nullable String patchBase64, @Nullable JsonNode diagnostics) {
    }

    private static final class StoredExecutionCheckpoint {
        final byte @Nullable [] patch;
        final @Nullable String diagnostics;

        StoredExecutionCheckpoint(byte @Nullable [] patch, @Nullable String diagnostics) {
            this.patch = patch;
            this.diagnostics = diagnostics;
        }
    }

    record Claim(UUID id, String owner, String prompt) {
    }

    record Outcome(State state, String reason, @Nullable String result, boolean cleanupFailed, @Nullable ByteBuffer verificationOutput,
                   @Nullable StoredExecutionCheckpoint executionCheckpoint, QuotaState.@Nullable Settlement quota,
                   QuotaState.@Nullable Cooldown cooldown) {
        static Outcome paused(String reason, QuotaState.@Nullable Settlement quota) {
            return new Outcome(State.PAUSED_RECOVERY, reason, null, false, null, null, quota, null);
        }

        static Outcome waiting(QuotaState.Settlement quota) {
            return new Outcome(State.WAITING_QUOTA, "PROVIDER_QUOTA_EXHAUSTED", null, false, null, null, quota, null);
        }

        Outcome withQuota(QuotaState.Settlement settlement) {
            return new Outcome(state, reason, result, cleanupFailed, verificationOutput, executionCheckpoint, settlement, cooldown);
        }

        Outcome withCooldown(QuotaState.Cooldown observed) {
            return new Outcome(state, reason, result, cleanupFailed, verificationOutput, executionCheckpoint, quota, observed);
        }

        static Outcome success(JsonNode value) {
            byte[] data = JSON.writeValueAsBytes(value);
            if (data.length > RESULT_LIMIT) {
                return failure("OUTPUT_LIMIT", false);
            }
            return new Outcome(State.SUCCEEDED, "COMPLETED", new String(data, StandardCharsets.UTF_8), false, null, null, null, null);
        }

        static Outcome failure(String reason, boolean cleanupFailed) {
            return new Outcome(State.FAILED, reason, null, cleanupFailed, null, null, null, null);
        }

        static Outcome verificationFailure(String reason, byte[] output) {
            var tail = output.length == 0 ? null : ByteBuffer.wrap(output).asReadOnlyBuffer();
            return new Outcome(State.FAILED, reason, null, false, tail, null, null, null);
        }

        // The caller supplies projected diagnostics, not raw RPC frames or tool output.
        static Outcome executionFailure(String reason, boolean cleanupFailed, byte @Nullable [] patch, JsonNode diagnostics) {
            return failure(reason, cleanupFailed).withExecutionCheckpoint(patch, diagnostics);
        }

        Outcome withExecutionCheckpoint(byte @Nullable [] patch, JsonNode diagnostics) {
            byte @Nullable [] snapshot = patch != null && patch.length <= EXECUTION_PATCH_LIMIT ? patch.clone() : null;
            String json = boundedDiagnostics(diagnostics);
            // Omit oversized artifacts independently; never store a truncated patch or malformed JSON.
            var checkpoint = snapshot == null && json == null ? null : new StoredExecutionCheckpoint(snapshot, json);
            return new Outcome(state, reason, result, cleanupFailed, verificationOutput, checkpoint, quota, cooldown);
        }

        private static @Nullable String boundedDiagnostics(JsonNode diagnostics) {
            var bytes = new ByteArrayOutputStream();
            var limited = new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    checkLength(1);
                    bytes.write(value);
                }

                @Override
                public void write(byte[] buffer, int offset, int length) throws IOException {
                    checkLength(length);
                    bytes.write(buffer, offset, length);
                }

                private void checkLength(int length) throws IOException {
                    if (length > EXECUTION_DIAGNOSTICS_LIMIT - bytes.size()) {
                        throw new IOException("execution diagnostics exceed byte limit");
                    }
                }
            };
            try {
                JSON.writeValue(limited, diagnostics);
                String json = bytes.toString(StandardCharsets.UTF_8);
                JSON.readTree(json); // Also enforce the reader's depth limit before persisting.
                return json;
            } catch (JacksonException e) {
                return null;
            }
        }
    }

    static final class Refusal extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;

        enum Kind {
            UNKNOWN_TASK("unknown task"), KEY_CONFLICT("idempotency key already used for a different submission"), // Identity
            QUEUE_FULL("task storage limit reached"), NOT_RETRYABLE("only failed, cancelled or interrupted tasks are retryable"), // Limits
            WORKER_LOCKED("another worker owns this queue"), SCHEMA("unsupported queue schema version"), // Startup
            WORKER_MODE("this queue requires Docker recovery on its original daemon and socket"), // Docker binding
            GITHUB_RETRY("GitHub tasks cannot be retried through the local queue");

            final String diagnostic;

            Kind(String diagnostic) {
                this.diagnostic = diagnostic;
            }

            Refusal error() {
                return new Refusal(this);
            }
        }

        final Kind kind;

        private Refusal(Kind kind) {
            super(kind.diagnostic);
            this.kind = kind;
        }
    }

    private final QueueDatabase database;

    TaskQueue(QueueDatabase database) throws SQLException, Refusal {
        this.database = database;
        migrate();
    }

    QueueDatabase.WorkerLock lockGithub() throws IOException, Refusal {
        return database.lockGithub();
    }

    private void migrate() throws SQLException, Refusal {
        transaction(true, connection -> {
            try (var sql = connection.createStatement()) {
                int version;
                try (var rows = sql.executeQuery("PRAGMA user_version")) {
                    rows.next();
                    version = rows.getInt(1);
                }
                if (version < 0 || version > SCHEMA_VERSION) {
                    throw Refusal.Kind.SCHEMA.error();
                }
                if (version == 0) {
                    // Migration 0 -> 1. No IF NOT EXISTS: incompatible partial schemas must fail closed.
                    sql.executeUpdate("""
                            CREATE TABLE tasks (
                                id TEXT NOT NULL UNIQUE,
                                idempotency_key TEXT NOT NULL UNIQUE,
                                retry_of TEXT REFERENCES tasks(id),
                                prompt TEXT NOT NULL,
                                state TEXT NOT NULL CHECK (state IN
                                    ('QUEUED','RUNNING','CANCEL_REQUESTED','SUCCEEDED','FAILED','CANCELLED','INTERRUPTED')),
                                owner TEXT,
                                result TEXT,
                                created_at TEXT NOT NULL,
                                updated_at TEXT NOT NULL,
                                CHECK ((owner IS NOT NULL) = (state IN ('RUNNING','CANCEL_REQUESTED'))),
                                CHECK ((result IS NOT NULL) = (state = 'SUCCEEDED'))
                            ) STRICT
                            """);
                    sql.executeUpdate("""
                            CREATE TABLE audit (
                                event_id INTEGER PRIMARY KEY,
                                task_id TEXT NOT NULL REFERENCES tasks(id),
                                from_state TEXT,
                                to_state TEXT NOT NULL,
                                reason TEXT NOT NULL,
                                at TEXT NOT NULL
                            ) STRICT
                            """);
                    sql.executeUpdate("CREATE INDEX audit_task ON audit(task_id, event_id)");
                }
                if (version < 2) {
                    sql.executeUpdate("""
                            CREATE TABLE docker_worker (
                                singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                                daemon TEXT NOT NULL,
                                socket TEXT NOT NULL,
                                scope TEXT NOT NULL
                            ) STRICT
                            """);
                }
                if (version < 3) {
                    GithubStore.migrate(sql);
                }
                if (version < 4) {
                    sql.executeUpdate("""
                            CREATE TABLE github_publication (
                                task_id TEXT NOT NULL PRIMARY KEY REFERENCES tasks(id),
                                repository INTEGER NOT NULL, slug TEXT NOT NULL, thread INTEGER NOT NULL,
                                observer INTEGER NOT NULL, base TEXT NOT NULL, base_commit TEXT NOT NULL, commit_sha TEXT NOT NULL
                            ) STRICT
                            """);
                }
                if (version < 5) {
                    sql.executeUpdate("""
                            ALTER TABLE tasks ADD COLUMN verification_output BLOB
                            CHECK (verification_output IS NULL OR
                                (github = 1 AND state = 'FAILED' AND length(verification_output) <= %d))
                            """.formatted(VERIFICATION_OUTPUT_LIMIT));
                }
                if (version < 6) {
                    sql.executeUpdate("""
                            ALTER TABLE tasks ADD COLUMN execution_patch BLOB
                            CHECK (execution_patch IS NULL OR
                                (state = 'FAILED' AND length(execution_patch) <= %d))
                            """.formatted(EXECUTION_PATCH_LIMIT));
                    sql.executeUpdate("""
                            ALTER TABLE tasks ADD COLUMN execution_diagnostics TEXT
                            CHECK (execution_diagnostics IS NULL OR
                                (state = 'FAILED' AND length(CAST(execution_diagnostics AS BLOB)) <= %d
                                 AND json_valid(execution_diagnostics)))
                            """.formatted(EXECUTION_DIAGNOSTICS_LIMIT));
                }
                if (version < 7) {
                    sql.executeUpdate("""
                            ALTER TABLE tasks ADD COLUMN quota_phase TEXT CHECK (quota_phase IS NULL OR
                                (github = 1 AND state = 'INTERRUPTED' AND quota_phase IN ('WAITING_QUOTA','PAUSED_RECOVERY')))
                            """);
                    QuotaState.migrate(sql);
                }
                if (version < 8) {
                    GithubStore.migrateAutomatic(sql);
                }
                if (version < 9) {
                    QuotaState.migrateAutomatic(sql);
                    sql.executeUpdate("PRAGMA user_version = 9");
                }
            }
            return null;
        });
    }

    record DockerEndpoint(String daemon, String socket) {
    }

    // Called only under the existing worker lock, before any launch or state recovery.
    @Nullable UUID dockerScope(@Nullable DockerEndpoint endpoint) throws SQLException, Refusal {
        return transaction(true, connection -> {
            String select = "SELECT daemon, socket, scope FROM docker_worker";
            try (var query = connection.createStatement(); var rows = query.executeQuery(select)) {
                if (rows.next()) {
                    if (!new DockerEndpoint(rows.getString(1), rows.getString(2)).equals(endpoint)) {
                        throw Refusal.Kind.WORKER_MODE.error();
                    }
                    return UUID.fromString(rows.getString(3));
                }
            }
            if (endpoint == null) {
                return null;
            }
            UUID scope = UUID.randomUUID();
            String bind = "INSERT INTO docker_worker VALUES (1, ?, ?, ?)";
            try (var insert = sql(connection, bind, endpoint.daemon, endpoint.socket, scope.toString())) {
                insert.executeUpdate();
            }
            return scope;
        });
    }

    Task submit(String key, @Nullable UUID retryOf, @Nullable String message) throws SQLException, Refusal {
        return transaction(true, connection -> {
            String prompt = retryOf == null ? Objects.requireNonNull(message) : prompt(connection, retryOf);
            String byKey = "SELECT " + COLUMNS + ", prompt FROM tasks WHERE idempotency_key = ?";
            try (var query = sql(connection, byKey, key); var rows = query.executeQuery()) {
                if (rows.next()) {
                    Task existing = task(rows);
                    if (!Objects.equals(existing.retryOf, retryOf) || !prompt.equals(rows.getString("prompt"))) {
                        throw Refusal.Kind.KEY_CONFLICT.error();
                    }
                    return existing;
                }
            }
            if (retryOf != null && !find(connection, retryOf).state.retryable()) {
                throw Refusal.Kind.NOT_RETRYABLE.error();
            }
            try (var count = connection.createStatement(); var rows = count.executeQuery("SELECT count(*) FROM tasks")) {
                rows.next();
                if (rows.getInt(1) >= TASK_LIMIT) {
                    throw Refusal.Kind.QUEUE_FULL.error();
                }
            }
            UUID id = UUID.randomUUID();
            String now = now();
            try (var insert = sql(connection, """
                    INSERT INTO tasks (id, idempotency_key, retry_of, prompt, state, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'QUEUED', ?, ?)
                    """, id.toString(), key, retryOf == null ? null : retryOf.toString(), prompt, now, now)) {
                insert.executeUpdate();
            }
            audit(connection, id, null, State.QUEUED, retryOf == null ? "SUBMITTED" : "RETRIED", now);
            return new Task(id, retryOf, State.QUEUED, now, now);
        });
    }

    List<Task> list(@Nullable UUID before) throws SQLException, Refusal {
        return transaction(false, connection -> {
            if (before != null) {
                find(connection, before);
            }
            String where = before == null ? "" : " WHERE rowid < (SELECT rowid FROM tasks WHERE id = ?)";
            String query = "SELECT " + COLUMNS + " FROM tasks" + where + " ORDER BY rowid DESC LIMIT " + PAGE_SIZE;
            var params = before == null ? new String[0] : new String[]{before.toString()};
            try (var stmt = sql(connection, query, params); var rows = stmt.executeQuery()) {
                var result = new ArrayList<Task>();
                while (rows.next()) {
                    result.add(task(rows));
                }
                return result;
            }
        });
    }

    Status status(UUID id) throws SQLException, Refusal {
        return status(id, false);
    }

    Status status(UUID id, boolean showVerificationOutput) throws SQLException, Refusal {
        return status(id, showVerificationOutput, false);
    }

    Status status(UUID id, boolean showVerificationOutput, boolean showExecutionCheckpoint) throws SQLException, Refusal {
        return transaction(false, connection -> {
            Task task;
            @Nullable String data;
            byte @Nullable [] output;
            byte @Nullable [] patch = null;
            @Nullable String diagnostics = null;
            String fields = ", result";
            if (showVerificationOutput) {
                fields += ", verification_output";
            }
            if (showExecutionCheckpoint) {
                fields += ", execution_patch, execution_diagnostics";
            }
            String details = "SELECT " + COLUMNS + fields + " FROM tasks WHERE id = ?";
            try (var query = sql(connection, details, id.toString()); var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw Refusal.Kind.UNKNOWN_TASK.error();
                }
                task = task(rows);
                data = rows.getString("result");
                output = showVerificationOutput ? rows.getBytes("verification_output") : null;
                if (showExecutionCheckpoint) {
                    patch = rows.getBytes("execution_patch");
                    diagnostics = rows.getString("execution_diagnostics");
                }
            }
            var events = new ArrayList<Event>();
            String history = "SELECT from_state, to_state, reason, at FROM audit WHERE task_id = ? ORDER BY event_id";
            try (var query = sql(connection, history, id.toString()); var rows = query.executeQuery()) {
                while (rows.next()) {
                    String from = rows.getString(1);
                    State to = State.valueOf(rows.getString(2));
                    events.add(new Event(from == null ? null : State.valueOf(from), to, rows.getString(3), rows.getString(4)));
                }
            }
            String verification = output == null ? null : new String(output, StandardCharsets.UTF_8);
            var checkpoint = patch == null && diagnostics == null ? null : new ExecutionCheckpoint(patch == null ? null : Base64
                    .getEncoder()
                    .encodeToString(patch), diagnostics == null ? null : JSON.readTree(diagnostics));
            var quota = QuotaState.status(connection, id, Instant.now());
            return new Status(task, data == null ? null : JSON.readTree(data), events, verification, checkpoint, quota);
        });
    }

    Task cancel(UUID id) throws SQLException, Refusal {
        return transaction(true, connection -> {
            Task task = find(connection, id);
            switch (task.state) {
                case QUEUED, WAITING_QUOTA, PAUSED_RECOVERY -> {
                    change(connection, id, task.state, null, State.CANCELLED, null, null, "CANCELLED_BEFORE_CLAIM");
                    QuotaState.settle(connection, id, State.CANCELLED, null, Instant.now());
                }
                case RUNNING -> {
                    if (publication(connection, id) != null) {
                        return task; // The remote-write fence won; a push or PR may already exist.
                    }
                    String owner = owner(connection, id);
                    change(connection, id, State.RUNNING, owner, State.CANCEL_REQUESTED, owner, null, "CANCEL_REQUESTED");
                }
                default -> {
                    return task;
                }
            }
            return find(connection, id);
        });
    }

    // Called only inside the same write transaction that consumes the reviewed GitHub revisions.
    static Claim claimGithub(Connection connection, String worker, String prompt) throws SQLException, Refusal {
        return claimGithub(connection, worker, prompt, false);
    }

    static Claim claimGithub(Connection connection, String worker, String prompt, boolean automatic) throws SQLException, Refusal {
        try (var count = connection.createStatement(); var rows = count.executeQuery("SELECT count(*) FROM tasks")) {
            rows.next();
            if (rows.getInt(1) >= TASK_LIMIT) {
                throw Refusal.Kind.QUEUE_FULL.error();
            }
        }
        UUID id = UUID.randomUUID();
        String now = now();
        try (var insert = sql(connection, """
                INSERT INTO tasks (id, idempotency_key, prompt, state, owner, created_at, updated_at, github)
                VALUES (?, ?, ?, 'RUNNING', ?, ?, ?, 1)
                """, id.toString(), "github:" + id, prompt, worker, now, now)) {
            insert.executeUpdate();
        }
        audit(connection, id, null, State.RUNNING, automatic ? "GITHUB_AUTOMATIC_CLAIM" : "GITHUB_SUPERVISED_CLAIM", now);
        return new Claim(id, worker, prompt);
    }

    @Nullable Claim claim(String worker) throws SQLException, Refusal {
        return transaction(true, connection -> {
            Claim claim;
            String oldest = "SELECT id, prompt FROM tasks WHERE state = 'QUEUED' AND github = 0 ORDER BY rowid LIMIT 1";
            try (var query = sql(connection, oldest); var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                claim = new Claim(UUID.fromString(rows.getString(1)), worker, rows.getString(2));
            }
            if (Thread.currentThread().isInterrupted()) {
                return null; // The busy handler may have acquired the write lock after shutdown was requested.
            }
            change(connection, claim.id, State.QUEUED, null, State.RUNNING, worker, null, "CLAIMED");
            return claim;
        });
    }

    record Publication(long repository, String slug, int thread, long observer, String base, String baseCommit, String commit) {
    }

    boolean beginPublication(Claim claim, Publication publication) throws SQLException, Refusal {
        return transaction(true, connection -> {
            if (Thread.currentThread().isInterrupted()) {
                return false;
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO github_publication (task_id, repository, slug, thread, observer, base, base_commit, commit_sha)
                    SELECT id, ?, ?, ?, ?, ?, ?, ? FROM tasks
                    WHERE id = ? AND github = 1 AND state = 'RUNNING' AND owner = ?
                    """)) {
                insert.setLong(1, publication.repository);
                insert.setString(2, publication.slug);
                insert.setInt(3, publication.thread);
                insert.setLong(4, publication.observer);
                insert.setString(5, publication.base);
                insert.setString(6, publication.baseCommit);
                insert.setString(7, publication.commit);
                insert.setString(8, claim.id.toString());
                insert.setString(9, claim.owner);
                if (insert.executeUpdate() != 1) {
                    return false;
                }
            }
            audit(connection, claim.id, State.RUNNING, State.RUNNING, "GITHUB_PUBLICATION_STARTED", now());
            return true;
        });
    }

    @Nullable Publication publication(UUID id) throws SQLException, Refusal {
        return transaction(false, connection -> publication(connection, id));
    }

    static @Nullable Publication publication(Connection connection, UUID id) throws SQLException {
        String select = "SELECT * FROM github_publication WHERE task_id = ?";
        try (var query = sql(connection, select, id.toString()); var rows = query.executeQuery()) {
            if (!rows.next()) {
                return null;
            }
            long repository = rows.getLong("repository");
            String slug = rows.getString("slug");
            int thread = rows.getInt("thread");
            long observer = rows.getLong("observer");
            var base = rows.getString("base");
            var baseCommit = rows.getString("base_commit");
            return new Publication(repository, slug, thread, observer, base, baseCommit, rows.getString("commit_sha"));
        }
    }

    Set<UUID> cancellationRequests(String worker) throws SQLException {
        String pending = "SELECT id FROM tasks WHERE owner = ? AND state = 'CANCEL_REQUESTED'";
        try (var connection = database.connect(); var query = sql(connection, pending, worker); var rows = query.executeQuery()) {
            var ids = new HashSet<UUID>();
            while (rows.next()) {
                ids.add(UUID.fromString(rows.getString(1)));
            }
            return ids;
        }
    }

    boolean finish(Claim claim, Outcome outcome, boolean stopping) throws SQLException, Refusal {
        return transaction(true, connection -> {
            String cleanup = outcome.cleanupFailed ? "_CLEANUP_FAILED" : "";
            String cancelReason = "CANCELLED" + cleanup;
            if (transition(connection, claim.id, State.CANCEL_REQUESTED, claim.owner, State.CANCELLED, null, null, cancelReason)) {
                settleQuota(connection, claim.id, State.CANCELLED, outcome);
                return true;
            }
            State state = outcome.state;
            if (stopping) {
                boolean recoverable = QuotaState.exists(connection, claim.id) && publication(connection, claim.id) == null;
                state = recoverable ? State.PAUSED_RECOVERY : State.INTERRUPTED;
            }
            String reason = (stopping ? "WORKER_STOPPED" : outcome.reason) + cleanup;
            if (!transition(connection, claim.id, State.RUNNING, claim.owner, state, null, stopping ? null : outcome.result, reason)) {
                return false;
            }
            settleQuota(connection, claim.id, state, outcome);
            // The RUNNING/owner transition and audit succeeded in this write transaction.
            if (state == State.FAILED && outcome.executionCheckpoint != null) {
                try (var statement = sql(connection, """
                        UPDATE tasks SET execution_diagnostics = ?, execution_patch = ? WHERE id = ?
                        """, outcome.executionCheckpoint.diagnostics)) {
                    statement.setBytes(2, outcome.executionCheckpoint.patch);
                    statement.setString(3, claim.id.toString());
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("could not save execution checkpoint");
                    }
                }
            }
            if (state == State.FAILED && outcome.verificationOutput != null) {
                try (var statement = connection.prepareStatement("UPDATE tasks SET verification_output = ? WHERE id = ?")) {
                    var tail = outcome.verificationOutput.duplicate();
                    byte[] bytes = new byte[tail.remaining()];
                    tail.get(bytes);
                    statement.setBytes(1, bytes);
                    statement.setString(2, claim.id.toString());
                    statement.executeUpdate();
                }
            }
            return true;
        });
    }

    private static void settleQuota(Connection connection, UUID id, State state, Outcome outcome) throws SQLException {
        QuotaState.settle(connection, id, state, outcome.quota, Instant.now());
        if (outcome.cooldown != null) {
            outcome.cooldown.persist(connection);
        }
    }

    /**
     * Called only after obtaining the OS worker lock. Prior execution is uncertain, not a retry.
     */
    void recover() throws SQLException, Refusal {
        recover(Instant.now());
    }

    void recover(Instant now) throws SQLException, Refusal {
        transaction(true, connection -> {
            record Abandoned(UUID id, State state, String owner) {
            }
            var abandoned = new ArrayList<Abandoned>();
            String active = "SELECT id, state, owner FROM tasks WHERE state IN ('RUNNING','CANCEL_REQUESTED')";
            try (var query = sql(connection, active); var rows = query.executeQuery()) {
                while (rows.next()) {
                    abandoned.add(new Abandoned(UUID.fromString(rows.getString(1)), State.valueOf(rows.getString(2)), rows.getString(3)));
                }
            }
            for (var task : abandoned) {
                State next = State.INTERRUPTED;
                if (QuotaState.exists(connection, task.id) && publication(connection, task.id) == null) {
                    next = task.state == State.CANCEL_REQUESTED ? State.CANCELLED : State.PAUSED_RECOVERY;
                }
                change(connection, task.id, task.state, task.owner, next, null, null, "WORKER_RESTARTED");
                QuotaState.settle(connection, task.id, next, null, now);
            }
            return null;
        });
    }

    private static Task task(ResultSet rows) throws SQLException {
        UUID id = UUID.fromString(rows.getString("id"));
        String parent = rows.getString("retry_of");
        UUID retryOf = parent == null ? null : UUID.fromString(parent);
        State state = State.valueOf(rows.getString("state"));
        return new Task(id, retryOf, state, rows.getString("created_at"), rows.getString("updated_at"));
    }

    private static Task find(Connection connection, UUID id) throws SQLException, Refusal {
        String metadata = "SELECT " + COLUMNS + " FROM tasks WHERE id = ?";
        try (var query = sql(connection, metadata, id.toString()); var rows = query.executeQuery()) {
            if (!rows.next()) {
                throw Refusal.Kind.UNKNOWN_TASK.error();
            }
            return task(rows);
        }
    }

    private static String prompt(Connection connection, UUID id) throws SQLException, Refusal {
        try (var query = sql(connection, "SELECT prompt, github FROM tasks WHERE id = ?", id.toString()); var rows = query.executeQuery()) {
            if (!rows.next()) {
                throw Refusal.Kind.UNKNOWN_TASK.error();
            }
            if (rows.getInt(2) != 0) {
                throw Refusal.Kind.GITHUB_RETRY.error();
            }
            return rows.getString(1);
        }
    }

    private static String owner(Connection connection, UUID id) throws SQLException {
        try (var query = sql(connection, "SELECT owner FROM tasks WHERE id = ?", id.toString()); var rows = query.executeQuery()) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static void change(Connection connection,
            UUID id,
            State from,
            @Nullable String owner,
            State to,
            @Nullable String newOwner,
            @Nullable String result,
            String reason) throws SQLException {
        if (!transition(connection, id, from, owner, to, newOwner, result, reason)) {
            throw new SQLException("state changed inside queue write transaction");
        }
    }

    static boolean transition(Connection connection,
            UUID id,
            State from,
            @Nullable String owner,
            State to,
            @Nullable String newOwner,
            @Nullable String result,
            String reason) throws SQLException {
        String now = now();
        try (var update = sql(connection, """
                UPDATE tasks SET state = ?, quota_phase = ?, owner = ?, result = ?, updated_at = ?
                WHERE id = ? AND state = ? AND quota_phase IS ? AND owner IS ?
                """, to.stored(), to.quotaPhase(), newOwner, result, now, id.toString(), from.stored(), from.quotaPhase(), owner)) {
            if (update.executeUpdate() == 0) {
                return false;
            }
        }
        audit(connection, id, from, to, reason, now);
        return true;
    }

    private static void audit(Connection connection,
            UUID id,
            @Nullable State from,
            State to,
            String reason,
            String now) throws SQLException {
        String insert = "INSERT INTO audit (task_id, from_state, to_state, reason, at) VALUES (?, ?, ?, ?, ?)";
        String previous = from == null ? null : from.name();
        try (var stmt = sql(connection, insert, id.toString(), previous, to.name(), reason, now)) {
            stmt.executeUpdate();
        }
    }

    private static String now() {
        return Instant.now().toString();
    }

    static PreparedStatement sql(Connection connection, String query, @Nullable String... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(query);
        try {
            for (int i = 0; i < values.length; i++) {
                statement.setString(i + 1, values[i]);
            }
            return statement;
        } catch (SQLException e) {
            statement.close();
            throw e;
        }
    }

    @FunctionalInterface
    interface Transaction<T extends @Nullable Object> {
        T run(Connection connection) throws SQLException, Refusal;
    }

    <T extends @Nullable Object> T transaction(boolean write, Transaction<T> operation) throws SQLException, Refusal {
        // Explicit transaction SQL avoids JDBC drivers that immediately begin another transaction on commit.
        try (var connection = database.connect(); var control = connection.createStatement()) {
            control.executeUpdate(write ? "BEGIN IMMEDIATE" : "BEGIN");
            try {
                T result = operation.run(connection);
                control.executeUpdate("COMMIT");
                return result;
            } catch (SQLException | Refusal | RuntimeException | Error e) {
                try {
                    control.executeUpdate("ROLLBACK");
                } catch (SQLException rollback) {
                    e.addSuppressed(rollback);
                }
                throw e;
            }
        }
    }
}
