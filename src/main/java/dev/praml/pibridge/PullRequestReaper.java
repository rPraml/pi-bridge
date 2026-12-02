package dev.praml.pibridge;

import java.io.IOException;
import java.sql.SQLException;
import tools.jackson.databind.JsonNode;

/**
 * A single read-only GitHub poll, with restartable local cleanup. Does not delete remote refs.
 */
final class PullRequestReaper {
    @FunctionalInterface
    interface PrReader {
        JsonNode get(String path) throws IOException, InterruptedException;
    }

    private final TaskStore store;
    private final WorktreeManager worktrees;
    private final PrReader pullRequests;
    private final String repository;
    private final long repositoryId;

    PullRequestReaper(TaskStore store, WorktreeManager worktrees, PrReader pullRequests, String repository, long repositoryId) {
        if (!repository.matches("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+") || repositoryId <= 0) {
            throw new IllegalArgumentException("Expected a trusted repository slug and ID");
        }
        this.store = store;
        this.worktrees = worktrees;
        this.pullRequests = pullRequests;
        this.repository = repository;
        this.repositoryId = repositoryId;
    }

    /**
     * Caller holds the installation lock and has confirmed no task processes are still running.
     */
    int poll() throws IOException, InterruptedException, SQLException {
        int removed = 0;
        for (var task : store.cleanupCandidates(repository)) {
            int issue = Math.toIntExact(task.issueNumber());
            String branch = worktrees.branch(issue);
            String path = worktrees.path(issue).toString();
            if (!branch.equals(task.branch()) || !path.equals(task.worktree())) {
                throw new IOException("Task worktree does not match the configured checkout");
            }
            Long number = task.prNumber();
            if (number == null) {
                throw new IOException("Cleanup candidate has no pull request number");
            }
            var pr = pullRequests.get("/repos/" + repository + "/pulls/" + number);
            if (!isClosed(pr, number, branch)) {
                continue;
            }
            if (task.state() == TaskStore.State.DONE && !store.transition(task.id(), task.state(), TaskStore.State.CLEANUP_PENDING)) {
                throw new SQLException("Task changed before cleanup");
            }
            worktrees.cleanup(issue, true, true);
            if (!store.transition(task.id(), TaskStore.State.CLEANUP_PENDING, TaskStore.State.CLOSED)) {
                throw new SQLException("Task changed during cleanup");
            }
            removed++;
        }
        return removed;
    }

    private boolean isClosed(JsonNode pr, long number, String branch) throws IOException {
        var head = pr.path("head");
        if (!equalsNumber(pr.path("number"), number) || !equalsNumber(pr
                .path("base")
                .path("repo")
                .path("id"), repositoryId) || !equalsNumber(head.path("repo").path("id"), repositoryId) || !branch.equals(head
                .path("ref")
                .stringValue(null))) {
            throw new IOException("Pull request identity does not match task");
        }
        return switch (pr.path("state").stringValue("")) {
            case "open" -> false;
            case "closed" -> {
                if (!pr.path("closed_at").isString() || pr.path("closed_at").stringValue().isBlank()) {
                    throw new IOException("Pull request closure is not confirmed");
                }
                yield true;
            }
            default -> throw new IOException("Unrecognized pull request state");
        };
    }

    private static boolean equalsNumber(JsonNode node, long number) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() == number;
    }
}
