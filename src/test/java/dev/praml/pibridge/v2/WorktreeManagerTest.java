package dev.praml.pibridge.v2;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorktreeManagerTest {
    @TempDir
    Path temp;

    private void run(Path directory, String... args) throws Exception {
        var cmd = new java.util.ArrayList<String>();
        cmd.add("git");
        cmd.addAll(java.util.List.of(args));
        var process = new ProcessBuilder(cmd).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(15, TimeUnit.SECONDS), "git timed out");
        assertEquals(0, process.exitValue(), output);
    }

    @Test
    void createsAndCleansUpClosedPrIncludingDirtyChanges() throws Exception {
        Path remote = temp.resolve("remote.git");
        Files.createDirectory(remote);
        run(temp, "init", "--bare", remote.toString());
        Path seed = temp.resolve("seed");
        Files.createDirectory(seed);
        run(seed, "init", "-b", "main");
        run(seed, "config", "user.email", "test@example.invalid");
        run(seed, "config", "user.name", "Test");
        Files.writeString(seed.resolve("README.md"), "hello");
        run(seed, "add", "README.md");
        run(seed, "commit", "-m", "initial");
        run(seed, "remote", "add", "origin", remote.toString());
        run(seed, "push", "-u", "origin", "main");

        Path base = temp.resolve("base");
        run(temp, "clone", "--branch", "main", remote.toString(), base.toString());
        var manager = new WorktreeManager(base, temp.resolve("worktrees"));
        Path worktree = manager.create(30, "main");
        assertTrue(Files.isRegularFile(worktree.resolve("README.md")));
        assertEquals("pi-bridge/issue-30", manager.branch(30));
        Files.writeString(worktree.resolve("dirty.txt"), "uncommitted");
        assertThrows(java.io.IOException.class, () -> manager.reconcile(30, true));
        assertTrue(Files.exists(worktree.resolve("dirty.txt")), "Missing remote does not discard local files");
        run(seed, "switch", "-c", manager.branch(30));
        Files.writeString(seed.resolve("README.md"), "authoritative remote");
        run(seed, "commit", "-am", "remote change");
        run(seed, "push", "origin", manager.branch(30));
        run(worktree, "config", "user.email", "test@example.invalid");
        run(worktree, "config", "user.name", "Test");
        Files.writeString(worktree.resolve("README.md"), "local conflict");
        run(worktree, "commit", "-am", "local change");
        assertThrows(IllegalStateException.class, () -> manager.reconcile(30, false));
        manager.reconcile(30, true);
        assertEquals("authoritative remote", Files.readString(worktree.resolve("README.md")));
        assertFalse(Files.exists(worktree.resolve("dirty.txt")));
        Files.writeString(worktree.resolve("dirty.txt"), "uncommitted");
        assertThrows(IllegalStateException.class, () -> manager.cleanup(30, false, true));
        assertThrows(IllegalStateException.class, () -> manager.cleanup(30, true, false));
        manager.cleanup(30, true, true);
        assertFalse(Files.exists(worktree));
        manager.cleanup(30, true, true); // idempotent
        run(seed, "ls-remote", "--exit-code", "origin", "refs/heads/" + manager.branch(30));
    }

    @Test
    void rejectsPathManipulation() throws Exception {
        Path base = temp.resolve("base");
        Files.createDirectory(base);
        Files.createDirectory(base.resolve(".git"));
        var manager = new WorktreeManager(base, temp.resolve("worktrees"));
        assertThrows(IllegalArgumentException.class, () -> manager.path(0));
        assertThrows(IllegalArgumentException.class, () -> manager.create(1, "../main"));
    }
}
