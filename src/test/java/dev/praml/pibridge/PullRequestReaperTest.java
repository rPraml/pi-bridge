package dev.praml.pibridge;

import dev.praml.pibridge.v2.TaskStore;
import dev.praml.pibridge.v2.WorktreeManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PullRequestReaperTest {
    private static final String REPO = "owner/repo";
    private static final int ISSUE = 12;
    @TempDir
    Path temp;
    private WorktreeManager worktrees;

    @BeforeEach
    void setup() throws Exception {
        var seed = Files.createDirectory(temp.resolve("seed"));
        git(seed, "init", "-b", "main");
        git(seed, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "--allow-empty", "-m", "seed");
        var base = temp.resolve("base");
        git(temp, "clone", seed.toString(), base.toString());
        worktrees = new WorktreeManager(base, temp.resolve("worktrees"));
        var checkout = worktrees.create(ISSUE, "main");
        Files.writeString(checkout.resolve("dirty"), "discard after verified closure");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void removesMergedAndUnmergedClosedPullRequests(boolean merged) throws Exception {
        try (var store = new TaskStore(temp.resolve("tasks.sqlite"))) {
            var task = task(store);
            var reaper = new PullRequestReaper(store, worktrees, path -> {
                assertEquals("/repos/owner/repo/pulls/42", path);
                return pr("closed", merged, 123);
            }, REPO, 123);
            assertEquals(1, reaper.poll());
            assertFalse(Files.exists(worktrees.path(ISSUE)));
            assertEquals(TaskStore.State.CLOSED, store.get(task.id()).orElseThrow().state());
            assertEquals(0, reaper.poll());
        }
    }

    @Test
    void leavesOpenAndUnverifiedPullRequestsAlone() throws Exception {
        try (var store = new TaskStore(temp.resolve("tasks.sqlite"))) {
            var task = task(store);
            assertEquals(0, new PullRequestReaper(store, worktrees, path -> pr("open", false, 123), REPO, 123).poll());
            var wrongRepository = new PullRequestReaper(store, worktrees, path -> pr("closed", false, 456), REPO, 123);
            assertThrows(IOException.class, wrongRepository::poll);
            var unavailable = new PullRequestReaper(store, worktrees, path -> {
                throw new IOException("GitHub unavailable");
            }, REPO, 123);
            assertThrows(IOException.class, unavailable::poll);
            assertTrue(Files.exists(worktrees.path(ISSUE).resolve("dirty")));
            assertEquals(TaskStore.State.DONE, store.get(task.id()).orElseThrow().state());
        }
    }

    @Test
    void settlesPendingCleanupAfterRestartButChecksClosureAgain() throws Exception {
        var database = temp.resolve("tasks.sqlite");
        try (var store = new TaskStore(database)) {
            var task = task(store);
            assertTrue(store.transition(task.id(), TaskStore.State.DONE, TaskStore.State.CLEANUP_PENDING));
        }
        worktrees.cleanup(ISSUE, true, true); // Simulate exit after removal but before the final SQLite update.
        try (var store = new TaskStore(database)) {
            var open = new PullRequestReaper(store, worktrees, path -> pr("open", false, 123), REPO, 123);
            assertEquals(0, open.poll());
            assertEquals(TaskStore.State.CLEANUP_PENDING, store.find(REPO, ISSUE).orElseThrow().state());
            var closed = new PullRequestReaper(store, worktrees, path -> pr("closed", false, 123), REPO, 123);
            assertEquals(1, closed.poll());
            assertEquals(TaskStore.State.CLOSED, store.find(REPO, ISSUE).orElseThrow().state());
        }
    }

    private TaskStore.Task task(TaskStore store) throws Exception {
        var task = store.create(REPO, ISSUE, worktrees.branch(ISSUE), worktrees.path(ISSUE));
        store.setPullRequest(task.id(), 42);
        assertTrue(store.transition(task.id(), TaskStore.State.PENDING, TaskStore.State.DONE));
        return task;
    }

    private static JsonNode pr(String state, boolean merged, int headId) {
        var pr = PiRpc.JSON.createObjectNode().put("number", 42).put("state", state).put("merged", merged);
        if (state.equals("closed")) {
            pr.put("closed_at", "2026-01-01T00:00:00Z");
        }
        pr.putObject("base").putObject("repo").put("id", 123);
        pr.putObject("head").put("ref", "pi-bridge/issue-12").putObject("repo").put("id", headId);
        return pr;
    }

    private static void git(Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        var child = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue(), new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            child.destroyForcibly();
        }
    }
}
