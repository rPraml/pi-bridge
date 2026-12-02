package dev.praml.pibridge;

import java.io.IOException;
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
        WAITING_INPUT, WAITING_QUOTA, WAITING_BUDGET, REVIEWING, DONE, FAILED, RECOVERY_REQUIRED, CLEANUP_PENDING, CLOSED;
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
            try (var insert = connection.prepareStatement("INSERT INTO v2_execution(id,prompt) VALUES(?,?)")) {
                insert.setString(1, created.id().toString());
                insert.setString(2, prompt);
                insert.executeUpdate();
            }
            connection.commit();
            return execution(created.id());
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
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

    public Execution advance(Execution current, State next, Checkpoint checkpoint) throws SQLException {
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
            connection.commit();
            return execution(current.task().id());
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private static boolean allowed(State from, State to) {
        return switch (from) {
            case PENDING -> to == State.PREPARING || to == State.DONE;
            case PREPARING -> to == State.PREPARING || to == State.STARTING || to == State.DONE;
            case STARTING -> List.of(State.STARTING, State.RUNNING, State.INTERRUPTED, State.DONE, State.RECOVERY_REQUIRED).contains(to);
            case RUNNING -> List.of(State.STARTING, State.DONE, State.FAILED, State.INTERRUPTED, State.RECOVERY_REQUIRED).contains(to);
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
