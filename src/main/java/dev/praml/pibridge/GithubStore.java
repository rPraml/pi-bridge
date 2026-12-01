package dev.praml.pibridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

import static dev.praml.pibridge.PiRpc.JSON;
import static dev.praml.pibridge.TaskQueue.sql;

/**
 * GitHub observations and handoff share the task queue's SQLite transaction. No network I/O here.
 */
final class GithubStore {
    enum Kind {
        ISSUE("issues"), REVIEW("pulls");

        private final String route;

        Kind(String route) {
            this.route = route;
        }

        String comments() {
            return "/" + route + "/comments";
        }

        String threadComments(int number) {
            return "/" + route + "/" + number + "/comments";
        }
    }

    record Source(Kind kind, long id) {
        String path() {
            return kind.comments() + "/" + id;
        }
    }

    record Revision(Source source, int thread, long author, Instant updated, String text, String hash) {
    }

    record Approval(long actor, @Nullable Long reaction, Instant at) {
    }

    record Approved(Revision revision, Approval approval) {
    }

    record StatusReaction(Revision revision, String content, int bit) {
    }

    record Batch(long repository, int thread, List<Revision> revisions, String prompt, String digest) {
        static Batch of(long repository, int thread, List<Revision> revisions) {
            var ordered = revisions
                    .stream()
                    .sorted(Comparator.comparing(Revision::updated).thenComparing(r -> r.source.kind).thenComparingLong(r -> r.source.id))
                    .toList();
            // JSON framing keeps source boundaries unambiguous. No issue body, review body, or mutable title.
            var root = JSON.createObjectNode().put("repositoryId", repository).put("thread", thread);
            var instructions = root.putArray("approvedComments");
            for (var revision : ordered) {
                instructions
                        .addObject()
                        .put("kind", revision.source.kind.name())
                        .put("id", revision.source.id)
                        .put("authorId", revision.author)
                        .put("updatedAt", revision.updated.toString())
                        .put("text", revision.text);
            }
            String prompt = JSON.writeValueAsString(root);
            return new Batch(repository, thread, ordered, prompt, hash(prompt));
        }
    }

    private final TaskQueue queue;

    GithubStore(TaskQueue queue) {
        this.queue = queue;
    }

    static void migrate(Statement sql) throws SQLException {
        sql.executeUpdate("ALTER TABLE tasks ADD COLUMN github INTEGER NOT NULL DEFAULT 0 CHECK (github IN (0, 1))");
        sql.executeUpdate("""
                CREATE TABLE github_binding (
                    name TEXT PRIMARY KEY, id INTEGER NOT NULL
                ) STRICT
                """);
        sql.executeUpdate("""
                CREATE TABLE github_repository (
                    repo INTEGER PRIMARY KEY, baseline TEXT NOT NULL
                ) STRICT
                """);
        sql.executeUpdate("""
                CREATE TABLE github_thread (
                    repo INTEGER NOT NULL REFERENCES github_repository(repo), number INTEGER NOT NULL, due TEXT NOT NULL,
                    PRIMARY KEY (repo, number)
                ) STRICT
                """);
        sql.executeUpdate("""
                CREATE TABLE github_revision (
                    repo INTEGER NOT NULL, number INTEGER NOT NULL, kind TEXT NOT NULL, source INTEGER NOT NULL,
                    author INTEGER NOT NULL, updated TEXT NOT NULL, hash TEXT NOT NULL, text TEXT NOT NULL,
                    actor INTEGER NOT NULL, reaction INTEGER, approved TEXT NOT NULL,
                    pending INTEGER NOT NULL, observed TEXT NOT NULL,
                    task TEXT REFERENCES tasks(id), status_bits INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (repo, kind, source, updated, hash),
                    FOREIGN KEY (repo, number) REFERENCES github_thread(repo, number)
                ) STRICT
                """);
        sql.executeUpdate("CREATE INDEX github_pending ON github_revision(repo, number, pending)");
        sql.executeUpdate("""
                CREATE TABLE github_audit (
                    event INTEGER PRIMARY KEY, repo INTEGER NOT NULL, kind TEXT NOT NULL, source INTEGER NOT NULL,
                    updated TEXT NOT NULL, hash TEXT NOT NULL, action TEXT NOT NULL, at TEXT NOT NULL
                ) STRICT
                """);
    }

    static void migrateAutomatic(Statement sql) throws SQLException {
        sql.executeUpdate("""
                CREATE TABLE github_automatic (
                    repo INTEGER PRIMARY KEY REFERENCES github_repository(repo),
                    scope TEXT NOT NULL, since TEXT NOT NULL
                ) STRICT
                """);
    }

    @Nullable Instant automaticSince(long repo, String scope) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(false, connection -> {
            String select = "SELECT since FROM github_automatic WHERE repo = ? AND scope = ?";
            try (var query = sql(connection, select, number(repo), scope); var rows = query.executeQuery()) {
                return rows.next() ? Instant.parse(rows.getString(1)) : null;
            }
        });
    }

    void activateAutomatic(long repo, String scope, Instant since) throws SQLException, TaskQueue.Refusal {
        queue.transaction(true, connection -> {
            try (var insert = sql(connection, """
                    INSERT INTO github_automatic VALUES (?, ?, ?)
                    ON CONFLICT (repo) DO UPDATE SET scope = excluded.scope, since = excluded.since
                    """, number(repo), scope, since.toString())) {
                insert.executeUpdate();
            }
            return null;
        });
    }

    void revokeAutomatic(String scope) throws SQLException, TaskQueue.Refusal {
        queue.transaction(true, connection -> {
            try (var delete = sql(connection, "DELETE FROM github_automatic WHERE scope = ?", scope)) {
                delete.executeUpdate();
            }
            return null;
        });
    }

    void bind(Map<String, Long> bindings) throws SQLException, TaskQueue.Refusal {
        queue.transaction(true, connection -> {
            for (var entry : bindings.entrySet()) {
                String name = entry.getKey();
                try (var insert = sql(connection, "INSERT OR IGNORE INTO github_binding VALUES (?, ?)", name, number(entry.getValue()))) {
                    insert.executeUpdate();
                }
                String select = "SELECT id FROM github_binding WHERE name = ?";
                try (var query = sql(connection, select, name); var rows = query.executeQuery()) {
                    if (!rows.next() || rows.getLong(1) != entry.getValue()) {
                        throw new SQLException("GitHub identity binding changed");
                    }
                }
            }
            return null;
        });
    }

    @Nullable Instant baseline(long repo) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(false, connection -> {
            String select = "SELECT baseline FROM github_repository WHERE repo = ?";
            try (var query = sql(connection, select, number(repo)); var rows = query.executeQuery()) {
                return rows.next() ? Instant.parse(rows.getString(1)) : null;
            }
        });
    }

    void initialize(long repo, Instant baseline) throws SQLException, TaskQueue.Refusal {
        queue.transaction(true, connection -> {
            try (var insert = sql(connection, "INSERT OR IGNORE INTO github_repository VALUES (?, ?)", number(repo), baseline.toString())) {
                insert.executeUpdate();
            }
            return null;
        });
    }

    void observe(long repo,
            int thread,
            Map<Source, Approved> approvals,
            Instant now,
            Duration debounce) throws SQLException, TaskQueue.Refusal {
        queue.transaction(true, connection -> {
            Set<Revision> current = new HashSet<>();
            approvals.values().forEach(a -> current.add(a.revision));
            String query = "SELECT * FROM github_revision WHERE repo = ? AND pending = 1" + (thread == 0 ? "" : " AND number = ?");
            var revoked = new ArrayList<Revision>();
            var params = thread == 0 ? new String[]{number(repo)} : new String[]{number(repo), number(thread)};
            try (var select = sql(connection, query, params); var rows = select.executeQuery()) {
                while (rows.next()) {
                    var revision = revision(rows);
                    if (!current.contains(revision)) {
                        revoked.add(revision);
                    }
                }
            }
            for (var revision : revoked) {
                updateRevision(connection, repo, revision, "pending = 0", "");
                audit(connection, repo, revision, "REVOKED", now);
            }
            for (var approved : approvals.values()) {
                observe(connection, repo, approved, now, debounce);
            }
            // This also bounds the historical dedup ledger. No automatic pruning or history replay.
            try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                    SELECT (SELECT count(*) FROM github_audit) <= 50000
                        AND (SELECT total(length(CAST(text AS BLOB))) FROM github_revision) <= 67108864
                    """)) {
                if (!rows.next() || rows.getInt(1) != 1) {
                    throw new SQLException("GitHub observation storage limit reached");
                }
            }
            return null;
        });
    }

    private static void observe(Connection connection, long repo, Approved approved, Instant now, Duration debounce) throws SQLException {
        var revision = approved.revision;
        var approval = approved.approval;
        boolean existing = false;
        boolean pending = false;
        boolean changedEvidence = false;
        String select = "SELECT task, pending, actor, reaction, approved FROM github_revision WHERE " + key();
        var keyValues = parameters(repo, revision);
        String approvedAt = approval.at.toString();
        try (var query = sql(connection, select, keyValues); var rows = query.executeQuery()) {
            if (rows.next()) {
                if (rows.getString("task") != null) {
                    return; // A consumed revision is never handed off twice, even if its evidence changes.
                }
                existing = true;
                pending = rows.getInt("pending") == 1;
                boolean sameReaction = Objects.equals(rows.getString("reaction"), reaction(approval));
                boolean sameTime = approvedAt.equals(rows.getString("approved"));
                changedEvidence = rows.getLong("actor") != approval.actor || !sameReaction || !sameTime;
            }
        }
        if (!pending) {
            try (var stmt = sql(connection, """
                    INSERT INTO github_thread VALUES (?, ?, ?)
                    ON CONFLICT (repo, number) DO UPDATE SET due = excluded.due
                    """, number(repo), number(revision.thread), now.plus(debounce).toString())) {
                stmt.executeUpdate();
            }
        }
        if (!existing) {
            insertRevision(connection, repo, revision, approval, now);
        } else if (!pending || changedEvidence) {
            String changes = "pending = 1, actor = ?, reaction = ?, approved = ?, observed = ?";
            var evidence = new @Nullable String[]{number(approval.actor), reaction(approval), approvedAt, now.toString()};
            updateRevision(connection, repo, revision, changes, "", evidence);
        }
        if (!pending || changedEvidence) {
            audit(connection, repo, revision, pending ? "EVIDENCE_CHANGED" : "APPROVED", now);
        }
    }

    private static void insertRevision(Connection connection, long repo, Revision r, Approval approval, Instant now) throws SQLException {
        String kind = r.source.kind.name();
        String source = number(r.source.id);
        String updated = r.updated.toString();
        String actor = number(approval.actor);
        String at = approval.at.toString();
        String author = number(r.author);
        String thread = number(r.thread);
        String query = """
                INSERT INTO github_revision (repo, number, kind, source, author, updated, hash, text,
                    actor, reaction, approved, pending, observed)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                """;
        String repoId = number(repo);
        String seen = now.toString();
        var reactionId = reaction(approval);
        var p = new @Nullable String[]{repoId, thread, kind, source, author, updated, r.hash, r.text, actor, reactionId, at, seen};
        try (var stmt = sql(connection, query, p)) {
            stmt.executeUpdate();
        }
    }

    List<Integer> readyThreads(long repo, Instant now, Instant since) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(false, connection -> {
            var threads = new java.util.TreeSet<Integer>();
            try (var query = sql(connection, """
                    SELECT r.number, r.approved, t.due FROM github_revision r
                    JOIN github_thread t USING (repo, number) WHERE r.repo = ? AND r.pending = 1
                    """, number(repo)); var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (Instant.parse(rows.getString("approved")).isAfter(since) && !now.isBefore(Instant.parse(rows.getString("due")))) {
                        threads.add(rows.getInt("number"));
                    }
                }
            }
            return List.copyOf(threads);
        });
    }

    @Nullable Batch ready(long repo, int thread, Instant now) throws SQLException, TaskQueue.Refusal {
        return ready(repo, thread, now, null);
    }

    @Nullable Batch ready(long repo, int thread, Instant now, @Nullable Instant since) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(false, connection -> ready(connection, repo, thread, now, since));
    }

    private static @Nullable Batch ready(Connection connection,
            long repo,
            int thread,
            Instant now,
            @Nullable Instant since) throws SQLException {
        String due = "SELECT due FROM github_thread WHERE repo = ? AND number = ?";
        String repoId = number(repo);
        String threadId = number(thread);
        try (var stmt = sql(connection, due, repoId, threadId); var rows = stmt.executeQuery()) {
            if (!rows.next() || now.isBefore(Instant.parse(rows.getString(1)))) {
                return null;
            }
        }
        String pending = "SELECT * FROM github_revision WHERE repo = ? AND number = ? AND pending = 1";
        try (var stmt = sql(connection, pending, repoId, threadId); var rows = stmt.executeQuery()) {
            var revisions = new ArrayList<Revision>();
            while (rows.next()) {
                if (since == null || Instant.parse(rows.getString("approved")).isAfter(since)) {
                    revisions.add(revision(rows));
                }
            }
            return revisions.isEmpty() ? null : Batch.of(repo, thread, revisions);
        }
    }

    TaskQueue.@Nullable Claim handoff(Batch reviewed, String worker, Instant now) throws SQLException, TaskQueue.Refusal {
        return handoff(reviewed, worker, now, null);
    }

    TaskQueue.@Nullable Claim handoff(Batch reviewed,
            String worker,
            Instant now,
            QuotaState.@Nullable Plan quota) throws SQLException, TaskQueue.Refusal {
        return handoff(reviewed, worker, now, quota == null ? null : quota.group(), quota, null);
    }

    TaskQueue.@Nullable Claim handoffAutomatic(Batch batch,
            String owner,
            Instant now,
            Instant since,
            String quotaGroup) throws SQLException, TaskQueue.Refusal {
        // New work shares the account gate; only supervised dispatch creates a resumable checkpoint plan.
        return handoff(batch, owner, now, quotaGroup, null, since);
    }

    private TaskQueue.@Nullable Claim handoff(Batch reviewed,
            String worker,
            Instant now,
            @Nullable String quotaGroup,
            QuotaState.@Nullable Plan quota,
            @Nullable Instant since) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(true, connection -> {
            var current = ready(connection, reviewed.repository, reviewed.thread, now, since);
            if (!reviewed.equals(current) || Thread.currentThread().isInterrupted()) {
                return null;
            }
            if (quotaGroup != null && !QuotaState.available(connection, quotaGroup, now.toEpochMilli())) {
                return null;
            }
            var claim = TaskQueue.claimGithub(connection, worker, reviewed.prompt, since != null);
            if (quota != null) {
                QuotaState.start(connection, claim.id(), quota);
            }
            for (var revision : reviewed.revisions) {
                updateRevision(connection, reviewed.repository, revision, "pending = 0, task = ?", " AND pending = 1", claim
                        .id()
                        .toString());
                audit(connection, reviewed.repository, revision, "DISPATCHED", now);
            }
            return claim;
        });
    }

    List<Approved> consumed(java.util.UUID task, long repo, int thread) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(false, connection -> {
            var result = new ArrayList<Approved>();
            String query = "SELECT * FROM github_revision WHERE task = ? AND repo = ? AND number = ?";
            try (var stmt = sql(connection, query, task.toString(), number(repo), number(thread)); var rows = stmt.executeQuery()) {
                while (rows.next()) {
                    long reaction = rows.getLong("reaction");
                    Long approvalReaction = rows.wasNull() ? null : reaction;
                    var approval = new Approval(rows.getLong("actor"), approvalReaction, Instant.parse(rows.getString("approved")));
                    result.add(new Approved(revision(rows), approval));
                }
            }
            return result;
        });
    }

    List<StatusReaction> reactions(long repo, Map<Source, Revision> current) throws SQLException, TaskQueue.Refusal {
        return queue.transaction(false, connection -> {
            var result = new ArrayList<StatusReaction>();
            try (var stmt = sql(connection, """
                    SELECT r.*, coalesce(t.quota_phase, t.state) AS state FROM github_revision r LEFT JOIN tasks t ON r.task = t.id
                    WHERE r.repo = ? AND (r.pending = 1 OR r.task IS NOT NULL) AND r.status_bits <> 7
                    """, number(repo)); var rows = stmt.executeQuery()) {
                while (rows.next() && result.size() < 20) {
                    var revision = revision(rows);
                    if (!revision.equals(current.get(revision.source))) {
                        continue;
                    }
                    int bits = rows.getInt("status_bits");
                    addReaction(result, revision, bits, 1, "eyes");
                    if (rows.getString("task") != null) {
                        addReaction(result, revision, bits, 2, "rocket");
                        String state = rows.getString("state");
                        if (TaskQueue.State.SUCCEEDED.name().equals(state)) {
                            addReaction(result, revision, bits, 4, "hooray");
                        } else if (!Set.of("RUNNING", "CANCEL_REQUESTED", "WAITING_QUOTA").contains(state)) {
                            addReaction(result, revision, bits, 4, "confused");
                        }
                    }
                }
            }
            return result;
        });
    }

    void reacted(long repo, StatusReaction status) throws SQLException, TaskQueue.Refusal {
        queue.transaction(true, connection -> {
            updateRevision(connection, repo, status.revision, "status_bits = status_bits | ?", "", number(status.bit));
            return null;
        });
    }

    private static void addReaction(List<StatusReaction> result, Revision revision, int bits, int bit, String content) {
        if ((bits & bit) == 0 && result.size() < 20) {
            result.add(new StatusReaction(revision, content, bit));
        }
    }

    private static void updateRevision(Connection connection,
            long repo,
            Revision revision,
            String set,
            String suffix,
            @Nullable String... values) throws SQLException {
        var keys = parameters(repo, revision);
        var parameters = new @Nullable String[values.length + keys.length];
        System.arraycopy(values, 0, parameters, 0, values.length);
        System.arraycopy(keys, 0, parameters, values.length, keys.length);
        try (var stmt = sql(connection, "UPDATE github_revision SET " + set + " WHERE " + key() + suffix, parameters)) {
            if (stmt.executeUpdate() != 1) {
                throw new SQLException("unexpected GitHub revision update");
            }
        }
    }

    private static String key() {
        return "repo = ? AND kind = ? AND source = ? AND updated = ? AND hash = ?";
    }

    private static String[] parameters(long repo, Revision r) {
        return new String[]{number(repo), r.source.kind.name(), number(r.source.id), r.updated.toString(), r.hash};
    }

    private static Revision revision(ResultSet rows) throws SQLException {
        var source = new Source(Kind.valueOf(rows.getString("kind")), rows.getLong("source"));
        var updated = Instant.parse(rows.getString("updated"));
        int thread = rows.getInt("number");
        long author = rows.getLong("author");
        return new Revision(source, thread, author, updated, rows.getString("text"), rows.getString("hash"));
    }

    private static void audit(Connection connection, long repo, Revision r, String action, Instant now) throws SQLException {
        String insert = """
                INSERT INTO github_audit (repo, kind, source, updated, hash, action, at) VALUES (?, ?, ?, ?, ?, ?, ?)
                """;
        String kind = r.source.kind.name();
        String source = number(r.source.id);
        try (var stmt = sql(connection, insert, number(repo), kind, source, r.updated.toString(), r.hash, action, now.toString())) {
            stmt.executeUpdate();
        }
    }

    private static @Nullable String reaction(Approval approval) {
        return approval.reaction == null ? null : number(approval.reaction);
    }

    private static String number(long value) {
        return Long.toString(value);
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
