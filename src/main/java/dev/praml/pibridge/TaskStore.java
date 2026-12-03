package dev.praml.pibridge;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Durable native task state. One coordinator process owns the database;
 * transitions and their checkpoints commit together.
 */
public final class TaskStore implements AutoCloseable {
    public enum State {
        PENDING, PREPARING, STARTING, RUNNING, INTERRUPTED, // Reserved for separate conversation, quota and review orchestration.
        WAITING_INPUT, WAITING_QUOTA, WAITING_BUDGET, REVIEWING, READY, FOLLOW_UP, DONE, FAILED, RECOVERY_REQUIRED, CLEANUP_PENDING, CLOSED;
    }

    public record Task(UUID id, String repository, long issueNumber, State state, // Task identity and current state.
                       String branch, String worktree, @Nullable String sessionPath, @Nullable Long prNumber) {
    }

    public record Execution(Task task, String prompt, @Nullable String base, @Nullable String boot, long pid, int continuations) {
    }

    public record Checkpoint(@Nullable String base, @Nullable String boot, long pid, int continuations, @Nullable String session,
                             @Nullable Long pullRequest) {
    }

    private final Connection connection;

    public TaskStore(Path database) throws SQLException, IOException {
        Path normalized = database.toAbsolutePath().normalize();
        if (normalized.getParent() == null) {
            throw new IllegalArgumentException("Invalid database path");
        }
        Files.createDirectories(normalized.getParent());
        connection = DriverManager.getConnection("jdbc:sqlite:" + normalized);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 1000");
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA synchronous = FULL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS v2_tasks(
                      id TEXT PRIMARY KEY NOT NULL,
                      repository TEXT NOT NULL,
                      issue_number INTEGER NOT NULL CHECK(issue_number > 0),
                      state TEXT NOT NULL,
                      branch TEXT NOT NULL,
                      worktree TEXT NOT NULL,
                      session_path TEXT,
                      pr_number INTEGER,
                      updated_at TEXT NOT NULL,
                      UNIQUE(repository, issue_number)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS v2_execution(
                      id TEXT PRIMARY KEY REFERENCES v2_tasks(id),
                      prompt TEXT NOT NULL,
                      base TEXT,
                      boot TEXT,
                      pid INTEGER NOT NULL DEFAULT 0,
                      continuations INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS v2_installation(
                      singleton INTEGER PRIMARY KEY CHECK(singleton=1),
                      config TEXT NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS issue_activation(
                      singleton INTEGER PRIMARY KEY CHECK(singleton=1), observer INTEGER NOT NULL, since TEXT NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS issue_events(
                      comment INTEGER PRIMARY KEY, task TEXT NOT NULL REFERENCES v2_tasks(id), created INTEGER NOT NULL,
                      proof TEXT NOT NULL, prompt TEXT NOT NULL, provider TEXT NOT NULL, model TEXT NOT NULL, thinking TEXT NOT NULL,
                      review INTEGER NOT NULL, budget TEXT NOT NULL, follow_up INTEGER NOT NULL, fenced INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS issue_events_task ON issue_events(task,created,comment)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS native_quota(
                      task TEXT PRIMARY KEY REFERENCES v2_tasks(id), account TEXT NOT NULL, binding TEXT NOT NULL,
                      reason TEXT NOT NULL, due INTEGER NOT NULL, retries INTEGER NOT NULL, ledger TEXT NOT NULL, transcript TEXT
                    )
                    """);
            statement.execute("CREATE TABLE IF NOT EXISTS native_quota_cooldowns(account TEXT PRIMARY KEY, due INTEGER NOT NULL)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS issue_approval_requests(
                      issue INTEGER PRIMARY KEY, digest TEXT NOT NULL, nonce TEXT NOT NULL, comment INTEGER
                    )
                    """);
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
    }

    public void bindInstallation(String config) throws SQLException {
        try (var insert = connection.prepareStatement("INSERT OR IGNORE INTO v2_installation VALUES(1,?)")) {
            insert.setString(1, config);
            insert.executeUpdate();
        }
        try (var statement = connection.createStatement(); var rs = statement.executeQuery("SELECT config FROM v2_installation")) {
            if (!rs.next() || !config.equals(rs.getString(1))) {
                throw new SQLException("Coordinator installation configuration changed");
            }
        }
    }

    public Execution enqueue(String repo, int issue, String branch, Path worktree, String prompt) throws SQLException {
        connection.setAutoCommit(false);
        try {
            var task = find(repo, issue);
            if (task.isPresent()) {
                var existing = execution(task.get().id());
                if (!existing.prompt().equals(prompt)) {
                    throw new SQLException("Issue already has a different task payload");
                }
                connection.commit();
                return existing;
            }
            var created = create(repo, issue, branch, worktree);
            insertExecution(created.id(), prompt);
            connection.commit();
            return execution(created.id());
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void insertExecution(UUID id, String prompt) throws SQLException {
        try (var insert = connection.prepareStatement("INSERT INTO v2_execution(id,prompt) VALUES(?,?)")) {
            insert.setString(1, id.toString());
            insert.setString(2, prompt);
            insert.executeUpdate();
        }
    }

    Instant activateIssues(long observer, Instant now) throws SQLException {
        try (var insert = connection.prepareStatement("INSERT OR IGNORE INTO issue_activation VALUES(1,?,?)")) {
            insert.setLong(1, observer);
            insert.setString(2, now.toString());
            insert.executeUpdate();
        }
        try (var statement = connection.createStatement(); var rs = statement.executeQuery("SELECT observer,since FROM issue_activation")) {
            if (!rs.next() || rs.getLong(1) != observer) {
                throw new SQLException("Issue observer identity changed");
            }
            return Instant.parse(rs.getString(2));
        }
    }

    record ApprovalRequest(String digest, String nonce, @Nullable Long comment) {
    }

    @Nullable ApprovalRequest approvalRequest(int issue) throws SQLException {
        try (var query = connection.prepareStatement("SELECT digest,nonce,comment FROM issue_approval_requests WHERE issue=?")) {
            query.setInt(1, issue);
            try (var rs = query.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                long comment = rs.getLong(3);
                Long reference = rs.wasNull() ? null : comment;
                return new ApprovalRequest(rs.getString(1), rs.getString(2), reference);
            }
        }
    }

    ApprovalRequest requestApproval(int issue, String digest) throws SQLException {
        String nonce = UUID.randomUUID().toString();
        try (var insert = connection.prepareStatement("""
                INSERT INTO issue_approval_requests VALUES(?,?,?,NULL)
                ON CONFLICT(issue) DO UPDATE SET digest=excluded.digest, nonce=excluded.nonce, comment=NULL
                """)) {
            insert.setInt(1, issue);
            insert.setString(2, digest);
            insert.setString(3, nonce);
            insert.executeUpdate();
        }
        return new ApprovalRequest(digest, nonce, null);
    }

    void clearApprovalRequest(int issue) throws SQLException {
        try (var delete = connection.prepareStatement("DELETE FROM issue_approval_requests WHERE issue=?")) {
            delete.setInt(1, issue);
            delete.executeUpdate();
        }
    }

    void confirmApprovalRequest(int issue, ApprovalRequest request, long comment) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE issue_approval_requests SET comment=? WHERE issue=? AND nonce=? AND comment IS NULL
                """)) {
            update.setLong(1, comment);
            update.setInt(2, issue);
            update.setString(3, request.nonce());
            if (update.executeUpdate() != 1) {
                throw new SQLException("Approval request changed");
            }
        }
    }

    Optional<IssueAssignment> latestIssueEvent(UUID task) throws SQLException {
        String sql = "SELECT * FROM issue_events WHERE task=? ORDER BY created DESC,comment DESC LIMIT 1";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, task.toString());
            try (var rs = query.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                var profile = new NativePiRunner.Profile(rs.getString("provider"), rs.getString("model"), rs.getString("thinking"));
                var options = new IssueAssignment.Options(profile, rs.getBoolean("review"), new BigDecimal(rs.getString("budget")));
                var created = Instant.ofEpochSecond(rs.getLong("created"));
                long comment = rs.getLong("comment");
                String proof = rs.getString("proof");
                String prompt = rs.getString("prompt");
                boolean followUp = rs.getBoolean("follow_up");
                boolean fenced = rs.getBoolean("fenced");
                var event = new IssueAssignment(comment, created, proof, prompt, options, followUp, fenced);
                return Optional.of(event);
            }
        }
    }

    boolean stageIssue(String repo, int issue, String branch, Path worktree, IssueAssignment event) throws SQLException {
        connection.setAutoCommit(false);
        try {
            var task = find(repo, issue).orElse(null);
            if (task == null && !event.followUp()) {
                task = create(repo, issue, branch, worktree);
                insertExecution(task.id(), event.prompt());
            } else if (task != null && event.followUp() && task.state() == State.DONE && task.prNumber() == null) {
                var previous = latestIssueEvent(task.id()).orElse(null);
                if (previous == null || !previous.fenced() || !event.follows(previous) || !event.options().equals(previous.options())) {
                    connection.rollback();
                    return false;
                }
                if (!transition(task.id(), State.DONE, State.FOLLOW_UP)) {
                    throw new SQLException("Task changed before follow-up");
                }
                try (var reset = connection.prepareStatement("UPDATE v2_execution SET continuations=0 WHERE id=?")) {
                    reset.setString(1, task.id().toString());
                    reset.executeUpdate();
                }
            } else {
                connection.rollback();
                return false;
            }
            try (var insert = connection.prepareStatement("""
                    INSERT OR IGNORE INTO issue_events(comment,task,created,proof,prompt,provider,model,thinking,review,budget,follow_up)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                var options = event.options();
                insert.setLong(1, event.comment());
                insert.setString(2, task.id().toString());
                insert.setLong(3, event.created().getEpochSecond());
                insert.setString(4, event.proof());
                insert.setString(5, event.prompt());
                insert.setString(6, options.profile().provider());
                insert.setString(7, options.profile().model());
                insert.setString(8, options.profile().thinking());
                insert.setBoolean(9, options.review());
                insert.setString(10, options.budget().toPlainString());
                insert.setBoolean(11, event.followUp());
                if (insert.executeUpdate() != 1) {
                    connection.rollback();
                    return false;
                }
            }
            connection.commit();
            return true;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    void replaceUnfencedIssue(Task task, IssueAssignment previous, IssueAssignment event) throws SQLException {
        if (previous.fenced() || previous.followUp() != event.followUp()) {
            throw new SQLException("Cannot replace a fenced or unrelated issue event");
        }
        try (var update = connection.prepareStatement("""
                UPDATE issue_events SET comment=?,created=?,proof=?,prompt=?,provider=?,model=?,thinking=?,review=?,budget=?
                WHERE task=? AND comment=? AND proof=? AND fenced=0
                AND EXISTS (SELECT 1 FROM v2_tasks WHERE id=task AND state IN ('PENDING','READY','INTERRUPTED','FOLLOW_UP'))
                """)) {
            var options = event.options();
            var profile = options.profile();
            update.setLong(1, event.comment());
            update.setLong(2, event.created().getEpochSecond());
            update.setString(3, event.proof());
            update.setString(4, event.prompt());
            update.setString(5, profile.provider());
            update.setString(6, profile.model());
            update.setString(7, profile.thinking());
            update.setBoolean(8, options.review());
            update.setString(9, options.budget().toPlainString());
            update.setString(10, task.id().toString());
            update.setLong(11, previous.comment());
            update.setString(12, previous.proof());
            if (update.executeUpdate() != 1) {
                throw new SQLException("Issue event changed before replacement");
            }
        }
    }

    public Execution execution(UUID id) throws SQLException {
        try (var query = connection.prepareStatement("SELECT * FROM v2_tasks JOIN v2_execution USING(id) WHERE id=?")) {
            query.setString(1, id.toString());
            try (var rs = query.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Task has no coordinator metadata");
                }
                var task = read(rs);
                var prompt = rs.getString("prompt");
                var base = rs.getString("base");
                var boot = rs.getString("boot");
                return new Execution(task, prompt, base, boot, rs.getLong("pid"), rs.getInt("continuations"));
            }
        }
    }

    List<Integer> unsettledIssues() throws SQLException {
        try (var statement = connection.createStatement(); var rs = statement.executeQuery("""
                SELECT issue_number FROM v2_tasks JOIN v2_execution USING(id) WHERE state IN ('PREPARING','STARTING','RUNNING')
                """)) {
            var issues = new ArrayList<Integer>();
            while (rs.next()) {
                issues.add(Math.toIntExact(rs.getLong(1)));
            }
            return List.copyOf(issues);
        }
    }

    public boolean hasOtherUnsettled(UUID id) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT 1 FROM v2_tasks JOIN v2_execution USING(id) WHERE id<>? AND state IN ('PREPARING','STARTING','RUNNING') LIMIT 1
                """)) {
            query.setString(1, id.toString());
            try (var rs = query.executeQuery()) {
                return rs.next();
            }
        }
    }

    NativeQuota.@Nullable Wait quota(UUID task) throws SQLException {
        try (var query = connection.prepareStatement("SELECT * FROM native_quota WHERE task=?")) {
            query.setString(1, task.toString());
            try (var rs = query.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                var reason = NativeQuota.Reason.valueOf(rs.getString("reason"));
                String account = rs.getString("account");
                String binding = rs.getString("binding");
                var ledger = rs.getString("ledger");
                var transcript = rs.getString("transcript");
                return new NativeQuota.Wait(account, binding, reason, rs.getLong("due"), rs.getInt("retries"), ledger, transcript);
            }
        }
    }

    long quotaUntil(String account) throws SQLException {
        try (var query = connection.prepareStatement("SELECT due FROM native_quota_cooldowns WHERE account=?")) {
            query.setString(1, account);
            try (var rs = query.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    public Execution advance(Execution current, State next, Checkpoint checkpoint) throws SQLException {
        return advance(current, next, checkpoint, null);
    }

    Execution advance(Execution current, State next, Checkpoint checkpoint, NativeQuota.@Nullable Wait quota) throws SQLException {
        if (!allowed(current.task().state(), next)) {
            throw new SQLException("Invalid coordinator transition");
        }
        connection.setAutoCommit(false);
        try (var task = connection.prepareStatement("""
                UPDATE v2_tasks SET state=?,session_path=?,pr_number=?,updated_at=? WHERE id=? AND state=?
                """); var meta = connection.prepareStatement("UPDATE v2_execution SET base=?,boot=?,pid=?,continuations=? WHERE id=?")) {
            String id = current.task().id().toString();
            task.setString(1, next.name());
            task.setString(2, checkpoint.session());
            task.setObject(3, checkpoint.pullRequest());
            task.setString(4, Instant.now().toString());
            task.setString(5, id);
            task.setString(6, current.task().state().name());
            meta.setString(1, checkpoint.base());
            meta.setString(2, checkpoint.boot());
            meta.setLong(3, checkpoint.pid());
            meta.setInt(4, checkpoint.continuations());
            meta.setString(5, id);
            if (task.executeUpdate() != 1 || meta.executeUpdate() != 1) {
                throw new SQLException("Coordinator state changed");
            }
            if (next == State.RUNNING) {
                try (var fence = connection.prepareStatement("""
                        UPDATE issue_events SET fenced=1 WHERE comment=(
                          SELECT comment FROM issue_events WHERE task=? ORDER BY created DESC,comment DESC LIMIT 1)
                        """)) {
                    fence.setString(1, id);
                    fence.executeUpdate();
                }
            }
            if (quota != null) {
                writeQuota(id, quota);
            } else if (next == State.DONE) {
                try (var delete = connection.prepareStatement("DELETE FROM native_quota WHERE task=?")) {
                    delete.setString(1, id);
                    delete.executeUpdate();
                }
            }
            connection.commit();
            return execution(current.task().id());
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void writeQuota(String id, NativeQuota.Wait wait) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO native_quota(task,account,binding,reason,due,retries,ledger,transcript) VALUES(?,?,?,?,?,?,?,?)
                ON CONFLICT(task) DO UPDATE SET account=excluded.account,binding=excluded.binding,
                  reason=excluded.reason,due=excluded.due,retries=excluded.retries,ledger=excluded.ledger,
                  transcript=excluded.transcript
                """)) {
            insert.setString(1, id);
            insert.setString(2, wait.account());
            insert.setString(3, wait.binding());
            insert.setString(4, wait.reason().name());
            insert.setLong(5, wait.due());
            insert.setInt(6, wait.retries());
            insert.setString(7, wait.ledger());
            insert.setString(8, wait.transcript());
            insert.executeUpdate();
        }
        try (var cooldown = connection.prepareStatement("""
                INSERT INTO native_quota_cooldowns(account,due) VALUES(?,?)
                ON CONFLICT(account) DO UPDATE SET due=max(due,excluded.due)
                """)) {
            cooldown.setString(1, wait.account());
            cooldown.setLong(2, wait.due());
            cooldown.executeUpdate();
        }
    }

    private static boolean allowed(State from, State to) {
        return switch (from) {
            case PENDING -> to == State.PREPARING || to == State.DONE;
            case PREPARING -> to == State.PREPARING || to == State.READY || to == State.DONE;
            case READY, FOLLOW_UP -> to == State.STARTING || to == State.DONE || to == State.RECOVERY_REQUIRED;
            case STARTING -> List
                    .of(State.STARTING, State.RUNNING, State.INTERRUPTED, State.DONE, State.RECOVERY_REQUIRED, State.WAITING_QUOTA)
                    .contains(to);
            case RUNNING -> List
                    .of(State.STARTING, State.DONE, State.FAILED, State.INTERRUPTED, State.RECOVERY_REQUIRED, State.WAITING_QUOTA)
                    .contains(to);
            case WAITING_QUOTA -> List.of(State.STARTING, State.DONE, State.RECOVERY_REQUIRED).contains(to);
            case INTERRUPTED -> to == State.STARTING || to == State.DONE || to == State.RECOVERY_REQUIRED;
            case DONE, FAILED, RECOVERY_REQUIRED -> to == State.DONE;
            default -> false;
        };
    }

    public Task create(String repository, long issueNumber, String branch, Path worktree) throws SQLException {
        boolean validRepository = repository != null && repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
        if (!validRepository || issueNumber <= 0 || branch == null || branch.isBlank() || worktree == null) {
            throw new IllegalArgumentException("Invalid task identity");
        }
        UUID id = UUID.randomUUID();
        try (PreparedStatement p = connection.prepareStatement("""
                INSERT INTO v2_tasks(id, repository, issue_number, state, branch, worktree, updated_at)
                VALUES(?,?,?,?,?,?,?)
                """)) {
            p.setString(1, id.toString());
            p.setString(2, repository);
            p.setLong(3, issueNumber);
            p.setString(4, State.PENDING.name());
            p.setString(5, branch);
            p.setString(6, worktree.toAbsolutePath().normalize().toString());
            p.setString(7, Instant.now().toString());
            p.executeUpdate();
        }
        return get(id).orElseThrow();
    }

    public Optional<Task> get(UUID id) throws SQLException {
        try (PreparedStatement p = connection.prepareStatement("SELECT * FROM v2_tasks WHERE id=?")) {
            p.setString(1, id.toString());
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    public Optional<Task> find(String repository, long issueNumber) throws SQLException {
        try (PreparedStatement p = connection.prepareStatement("SELECT * FROM v2_tasks WHERE repository=? AND issue_number=?")) {
            p.setString(1, repository);
            p.setLong(2, issueNumber);
            try (ResultSet rs = p.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    public List<Task> cleanupCandidates(String repository) throws SQLException {
        try (PreparedStatement p = connection.prepareStatement("""
                SELECT * FROM v2_tasks WHERE repository=? AND pr_number IS NOT NULL
                  AND state IN ('DONE','CLEANUP_PENDING') ORDER BY issue_number
                """)) {
            p.setString(1, repository);
            try (ResultSet rs = p.executeQuery()) {
                var result = new ArrayList<Task>();
                while (rs.next()) {
                    result.add(read(rs));
                }
                return List.copyOf(result);
            }
        }
    }

    public boolean transition(UUID id, State expected, State next) throws SQLException {
        try (PreparedStatement p = connection.prepareStatement("UPDATE v2_tasks SET state=?, updated_at=? WHERE id=? AND state=?")) {
            p.setString(1, next.name());
            p.setString(2, Instant.now().toString());
            p.setString(3, id.toString());
            p.setString(4, expected.name());
            return p.executeUpdate() == 1;
        }
    }

    public void setSession(UUID id, String sessionPath) throws SQLException {
        if (sessionPath == null || !Path.of(sessionPath).isAbsolute()) {
            throw new IllegalArgumentException("Expected absolute session path");
        }
        updateReference(id, "session_path", sessionPath);
    }

    public void setPullRequest(UUID id, long number) throws SQLException {
        if (number <= 0) {
            throw new IllegalArgumentException("Invalid PR number");
        }
        updateReference(id, "pr_number", number);
    }

    private void updateReference(UUID id, String column, Object value) throws SQLException {
        // Column is selected only from the two fixed constants above.
        try (PreparedStatement p = connection.prepareStatement("UPDATE v2_tasks SET " + column + "=?, updated_at=? WHERE id=?")) {
            p.setObject(1, value);
            p.setString(2, Instant.now().toString());
            p.setString(3, id.toString());
            if (p.executeUpdate() != 1) {
                throw new SQLException("Unknown task");
            }
        }
    }

    private static Task read(ResultSet rs) throws SQLException {
        long pr = rs.getLong("pr_number");
        @Nullable Long prNumber = rs.wasNull() ? null : pr;
        var id = UUID.fromString(rs.getString("id"));
        var state = State.valueOf(rs.getString("state"));
        String repository = rs.getString("repository");
        long issue = rs.getLong("issue_number");
        String branch = rs.getString("branch");
        String worktree = rs.getString("worktree");
        return new Task(id, repository, issue, state, branch, worktree, rs.getString("session_path"), prNumber);
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
