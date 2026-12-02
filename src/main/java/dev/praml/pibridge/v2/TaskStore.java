package dev.praml.pibridge.v2;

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

/**
 * Fresh v2-only task state. No migration from v1. One coordinator process owns
 * the database; transitions are conditional and therefore idempotent.
 */
public final class TaskStore implements AutoCloseable {
    public enum State {
        PENDING, RUNNING, WAITING_INPUT, WAITING_QUOTA, WAITING_BUDGET, REVIEWING, DONE, FAILED, CLEANUP_PENDING, CLOSED
    }

    public record Task(UUID id, String repository, long issueNumber, State state, String branch, String worktree, String sessionPath,
                       Long prNumber) {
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
        }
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
        Long prNumber = rs.wasNull() ? null : pr;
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
