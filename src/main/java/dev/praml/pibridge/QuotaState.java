package dev.praml.pibridge;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.TaskQueue.State.PAUSED_RECOVERY;
import static dev.praml.pibridge.TaskQueue.State.RUNNING;
import static dev.praml.pibridge.TaskQueue.State.WAITING_QUOTA;
import static dev.praml.pibridge.TaskQueue.sql;

/**
 * A durable single-flight per configured account group in the installation's dispatch queue.
 */
final class QuotaState {
    private static final long CADENCE = Duration.ofMinutes(15).toMillis();
    // Includes manual continuations: switching modes cannot replenish unattended attempts.
    private static final int MAX_UNATTENDED_PROBES = 3;

    private QuotaState() {
    }

    record Plan(String slot, String group, String repository, int thread, String digest, String fingerprint, boolean automatic) {
        Plan(String slot, String group, String repository, int thread, String digest, String fingerprint) {
            this(slot, group, repository, thread, digest, fingerprint, false);
        }
    }

    record Saved(Plan plan, long generation, @Nullable String seal, @Nullable String balance, long eligible, long waiting, long waitSince,
                 int probes, long sealedGeneration, long reportedGeneration) {
    }

    record Settlement(long generation, @Nullable String seal, @Nullable String balance, @Nullable ObjectNode diagnostics, long now,
                      long providerRetryAt) {
    }

    static void migrate(Statement sql) throws SQLException {
        sql.executeUpdate("""
                CREATE TABLE quota_task (
                    task TEXT PRIMARY KEY REFERENCES tasks(id), slot TEXT NOT NULL UNIQUE, quota_group TEXT NOT NULL,
                    repository TEXT NOT NULL, thread INTEGER NOT NULL, digest TEXT NOT NULL, fingerprint TEXT NOT NULL,
                    generation INTEGER NOT NULL DEFAULT 1, seal TEXT, balance TEXT,
                    eligible INTEGER NOT NULL DEFAULT 0, waiting INTEGER NOT NULL DEFAULT 0,
                    wait_since INTEGER NOT NULL DEFAULT 0, probes INTEGER NOT NULL DEFAULT 0,
                    sealed_generation INTEGER, reported_generation INTEGER, diagnostics TEXT
                ) STRICT
                """);
        sql.executeUpdate("""
                CREATE TABLE quota_group (
                    name TEXT PRIMARY KEY, eligible INTEGER NOT NULL, holder TEXT REFERENCES tasks(id)
                ) STRICT
                """);
    }

    static void migrateAutomatic(Statement sql) throws SQLException {
        sql.executeUpdate("ALTER TABLE quota_task ADD COLUMN automatic INTEGER NOT NULL DEFAULT 0 CHECK (automatic IN (0, 1))");
    }

    // Only the owning automatic loop may continue its tasks; supervised timers remain independent.
    static @Nullable UUID nextAutomatic(Connection connection, String group, Instant clock) throws SQLException {
        long now = clock.toEpochMilli();
        if (!available(connection, group, now)) {
            return null;
        }
        try (var stmt = connection.prepareStatement("""
                SELECT q.task FROM quota_task q JOIN tasks t ON t.id = q.task
                WHERE q.automatic = 1 AND q.quota_group = ? AND q.eligible <= ? AND q.probes < ?
                  AND t.quota_phase = 'WAITING_QUOTA'
                ORDER BY q.eligible, q.task LIMIT 1
                """)) {
            stmt.setString(1, group);
            stmt.setLong(2, now);
            stmt.setInt(3, MAX_UNATTENDED_PROBES);
            try (var rows = stmt.executeQuery()) {
                return rows.next() ? UUID.fromString(rows.getString(1)) : null;
            }
        }
    }

    static boolean available(Connection connection, String group, long now) throws SQLException {
        try (var stmt = sql(connection, "SELECT eligible, holder FROM quota_group WHERE name = ?", group); var rows = stmt.executeQuery()) {
            return !rows.next() || (rows.getString(2) == null && rows.getLong(1) <= now);
        }
    }

    record Cooldown(String group, long eligible) {
        static Cooldown confirmed(String group, Instant now, long providerRetry) {
            return new Cooldown(group, Math.max(now.toEpochMilli() + CADENCE, providerRetry));
        }

        void persist(Connection connection) throws SQLException {
            try (var stmt = sql(connection, """
                    INSERT INTO quota_group (name, eligible) VALUES (?, ?)
                    ON CONFLICT(name) DO UPDATE SET eligible = max(quota_group.eligible, excluded.eligible)
                    """, group, Long.toString(eligible))) {
                stmt.executeUpdate();
            }
        }
    }

    static void start(Connection connection, UUID id, Plan plan) throws SQLException {
        try (var stmt = sql(connection, """
                        INSERT INTO quota_task(task, slot, quota_group, repository, thread, digest, fingerprint, automatic)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, id.toString(), plan.slot, plan.group, plan.repository, Integer.toString(plan.thread), // identity
                plan.digest, plan.fingerprint, plan.automatic ? "1" : "0")) {
            stmt.executeUpdate();
        }
        hold(connection, id, plan.group);
    }

    private static void hold(Connection connection, UUID id, String group) throws SQLException {
        try (var stmt = sql(connection, """
                INSERT INTO quota_group VALUES (?, 0, ?) ON CONFLICT(name) DO UPDATE SET holder = excluded.holder
                WHERE quota_group.holder IS NULL
                """, group, id.toString())) {
            if (stmt.executeUpdate() != 1) {
                throw new SQLException("quota group already held");
            }
        }
    }

    static boolean exists(Connection connection, UUID id) throws SQLException {
        return read(connection, id) != null;
    }

    static @Nullable Saved read(Connection connection, UUID id) throws SQLException {
        try (var stmt = sql(connection, "SELECT * FROM quota_task WHERE task = ?", id.toString()); var rows = stmt.executeQuery()) {
            if (!rows.next()) {
                return null;
            }
            var plan = new Plan(rows.getString("slot"), rows.getString("quota_group"), // scope
                    rows.getString("repository"), rows.getInt("thread"), rows.getString("digest"), // consumed approval
                    rows.getString("fingerprint"), rows.getBoolean("automatic"));
            return new Saved(plan, rows.getLong("generation"), rows.getString("seal"), rows.getString("balance"), // checkpoint
                    rows.getLong("eligible"), rows.getLong("waiting"), rows.getLong("wait_since"), rows.getInt("probes"), // schedule
                    rows.getLong("sealed_generation"), rows.getLong("reported_generation"));
        }
    }

    static boolean unattendedRemaining(int probes) {
        return probes < MAX_UNATTENDED_PROBES;
    }

    static boolean due(Saved saved, Instant now, boolean unattended) {
        return saved.eligible <= now.toEpochMilli() && (unattended ? unattendedRemaining(saved.probes) : !saved.plan.automatic);
    }

    static void pause(Connection connection, UUID id, String reason, Instant now) throws SQLException {
        if (TaskQueue.transition(connection, id, WAITING_QUOTA, null, PAUSED_RECOVERY, null, null, reason)) {
            settle(connection, id, PAUSED_RECOVERY, null, now);
        }
    }

    static TaskQueue.@Nullable Claim claim(Connection connection,
            UUID id,
            Saved expected,
            String owner,
            Instant clock,
            boolean unattended) throws SQLException {
        long now = clock.toEpochMilli();
        if (!due(expected, clock, unattended) || !available(connection, expected.plan.group, now)) {
            return null;
        }
        if (!expected.equals(read(connection, id))) {
            return null;
        }
        if (TaskQueue.publication(connection, id) != null) {
            pause(connection, id, "RESUME_PUBLICATION_ALREADY_FENCED", clock);
            return null;
        }
        boolean sealed = expected.seal != null && expected.sealedGeneration == expected.generation;
        boolean accounted = expected.balance != null && expected.reportedGeneration == expected.generation;
        if (!sealed || !accounted) {
            pause(connection, id, "RESUME_CHECKPOINT_MISSING", clock);
            return null;
        }
        String reason = unattended ? "QUOTA_FALLBACK_CLAIMED" : "QUOTA_PROBE_CLAIMED";
        if (!TaskQueue.transition(connection, id, WAITING_QUOTA, null, RUNNING, owner, null, reason)) {
            return null;
        }
        try (var stmt = sql(connection, """
                UPDATE quota_task SET generation = generation + 1, probes = probes + 1, waiting = waiting + ?, wait_since = 0
                WHERE task = ? AND generation = ?
                """, Long.toString(waited(expected, now)), id.toString(), Long.toString(expected.generation))) {
            if (stmt.executeUpdate() != 1) {
                throw new SQLException("quota generation changed");
            }
        }
        hold(connection, id, expected.plan.group);
        return new TaskQueue.Claim(id, owner, ""); // The consumed assignment is never loaded for a continuation.
    }

    static void settle(Connection connection,
            UUID id,
            TaskQueue.State state,
            @Nullable Settlement result,
            Instant clock) throws SQLException {
        var saved = read(connection, id);
        if (saved == null) {
            return;
        }
        long now = result == null ? clock.toEpochMilli() : result.now;
        boolean waiting = state == WAITING_QUOTA;
        boolean missingCheckpoint = result == null || result.seal == null || result.balance == null;
        if ((result != null && result.generation != saved.generation) || (waiting && missingCheckpoint)) {
            throw new SQLException("invalid quota settlement generation or checkpoint");
        }
        long providerRetry = result == null ? 0 : result.providerRetryAt;
        var evidence = result == null ? null : result.diagnostics;
        boolean confirmedQuota = evidence != null && "QUOTA_EXHAUSTED".equals(evidence
                .path("providerFailure")
                .stringValue(null)) && evidence.path("providerStatus").intValue(0) == 429 && "usage_limit_reached".equals(evidence
                .path("providerCode")
                .stringValue(null));
        // Cancellation does not erase confirmed provider evidence or its shared cooldown.
        boolean failedProbe = saved.probes > 0 && state != TaskQueue.State.SUCCEEDED;
        long delay = waiting || state == PAUSED_RECOVERY || failedProbe || confirmedQuota ? Math.max(now + CADENCE, providerRetry) : 0;
        try (var stmt = sql(connection, """
                UPDATE quota_group SET holder = NULL, eligible = max(eligible, CAST(? AS INTEGER)) WHERE name = ? AND holder = ?
                """, Long.toString(delay), saved.plan.group, id.toString())) {
            stmt.executeUpdate();
        }
        String seal = result == null ? null : result.seal;
        String balance = result == null ? null : result.balance;
        var diagnostics = result == null ? null : result.diagnostics;
        String generation = Long.toString(saved.generation);
        try (var stmt = sql(connection, """
                        UPDATE quota_task SET seal = coalesce(?, seal), balance = coalesce(?, balance),
                          eligible = ?, waiting = waiting + ?, wait_since = ?, diagnostics = coalesce(?, diagnostics),
                          sealed_generation = coalesce(?, sealed_generation), reported_generation = coalesce(?, reported_generation)
                        WHERE task = ?
                        """, seal, balance, // checkpoint
                Long.toString(waiting ? delay : 0), Long.toString(waited(saved, now)), Long.toString(waiting ? now : 0), // timing
                diagnostics == null ? null : diagnostics.toString(), seal == null ? null : generation, // availability
                diagnostics == null ? null : generation, id.toString())) {
            stmt.executeUpdate();
        }
    }

    private static long waited(Saved saved, long now) {
        return saved.waitSince == 0 ? 0 : Math.max(0, now - saved.waitSince);
    }

    static @Nullable ObjectNode status(Connection connection, UUID id, Instant clock) throws SQLException {
        var saved = read(connection, id);
        if (saved == null) {
            return null;
        }
        long now = clock.toEpochMilli();
        var doc = JSON
                .createObjectNode()
                .put("generation", saved.generation)
                .put("automaticDispatch", saved.plan.automatic)
                .put("probeCount", saved.probes)
                .put("waitingMillis", saved.waiting + waited(saved, now))
                .put("sealedCheckpoint", saved.seal != null)
                .put("privateInspection", true);
        if (saved.eligible > 0) {
            long eligibility = saved.eligible;
            String query = "SELECT eligible FROM quota_group WHERE name = ?";
            try (var stmt = sql(connection, query, saved.plan.group); var rows = stmt.executeQuery()) {
                if (rows.next()) {
                    eligibility = Math.max(eligibility, rows.getLong(1));
                }
            }
            doc.put("nextProbeAt", Instant.ofEpochMilli(eligibility).toString());
        }
        if (saved.sealedGeneration > 0) {
            doc.put("sealedGeneration", saved.sealedGeneration);
        }
        doc.put("latestAccountingUncertain", saved.reportedGeneration != saved.generation);
        String details = "SELECT diagnostics FROM quota_task WHERE task = ?";
        try (var stmt = sql(connection, details, id.toString()); var rows = stmt.executeQuery()) {
            if (rows.next()) {
                var diagnostics = rows.getString(1);
                if (diagnostics != null) {
                    var execution = JSON.readTree(diagnostics);
                    var counts = execution.path("observed");
                    long requests = counts.path("requests").longValue(-1);
                    long completed = counts.path("completed").longValue(-1);
                    long usage = counts.path("usageSamples").longValue(-1);
                    long rejected = counts.path("quotaRejections").longValue(-1);
                    if (!"reserved".equals(execution
                            .path("requestConfidence")
                            .stringValue(null)) || requests < 0 || requests != completed || usage + rejected != completed) {
                        doc.put("latestAccountingUncertain", true);
                    }
                    doc.set("execution", execution);
                }
            }
        }
        return doc;
    }
}
