package dev.praml.pibridge.v2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Manages issue-specific worktrees in a trusted base clone. The coordinator must
 * hold exclusive task ownership and stop Pi before reconciling or cleaning up.
 * Remote branches are never modified by this class.
 */
public final class WorktreeManager {
    private static final Duration COMMAND_TIMEOUT = Duration.ofMinutes(2);
    private static final int OUTPUT_LIMIT = 65536;
    private final Path repository;
    private final Path worktrees;

    public WorktreeManager(Path repository, Path worktrees) throws IOException {
        this.repository = repository.toRealPath();
        if (!Files.isDirectory(this.repository.resolve(".git"))) {
            throw new IllegalArgumentException("Expected a non-bare base repository");
        }
        this.worktrees = worktrees.toAbsolutePath().normalize();
        Files.createDirectories(this.worktrees);
        if (!this.worktrees.equals(this.worktrees.toRealPath())) {
            throw new IllegalArgumentException("Worktree root must not be a symlink");
        }
    }

    public String branch(int issue) {
        requireIssue(issue);
        return "pi-bridge/issue-" + issue;
    }

    public Path path(int issue) {
        requireIssue(issue);
        return worktrees.resolve("issue-" + issue);
    }

    /**
     * Create a fresh worktree from the latest fetched remote default branch.
     */
    public Path create(int issue, String defaultBranch) throws IOException, InterruptedException {
        boolean validRef = defaultBranch.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}");
        if (!validRef || defaultBranch.contains("..") || defaultBranch.endsWith("/") || defaultBranch.contains("//")) {
            throw new IllegalArgumentException("Invalid default branch");
        }
        Path target = path(issue);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Worktree already exists: " + target);
        }
        String commit = fetch(defaultBranch);
        git(repository, "worktree", "add", "-b", branch(issue), target.toString(), commit);
        return target;
    }

    /**
     * Discard local divergence and conflicts only in the registered, inactive task checkout.
     */
    public void reconcile(int issue, boolean agentFullyStopped) throws IOException, InterruptedException {
        if (!agentFullyStopped) {
            throw new IllegalStateException("Reconciliation requires a stopped agent tree");
        }
        Path target = path(issue);
        if (!registered(issue) || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing registered worktree: " + target);
        }
        // Missing remote task branch is not permission to discard unpublished local work.
        String commit = fetch(branch(issue));
        git(target, "reset", "--hard", commit);
        git(target, "clean", "-ffdx");
    }

    /**
     * A merged or unmerged, confirmed closed PR makes dirty work disposable.
     */
    public void cleanup(int issue, boolean prConfirmedClosed, boolean agentFullyStopped) throws IOException, InterruptedException {
        if (!prConfirmedClosed || !agentFullyStopped) {
            throw new IllegalStateException("Cleanup requires confirmed closed PR and stopped agent tree");
        }
        Path target = path(issue);
        if (registered(issue)) {
            git(repository, "worktree", "remove", "--force", target.toString());
        } else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Target is not a registered worktree: " + target);
        }
        var branches = git(repository, "for-each-ref", "--format=%(refname)", "refs/heads/" + branch(issue));
        if (branches.lines().anyMatch(("refs/heads/" + branch(issue))::equals)) {
            git(repository, "branch", "-D", branch(issue));
        }
    }

    private boolean registered(int issue) throws IOException, InterruptedException {
        Path target = path(issue);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Worktree must not be a symlink: " + target);
        }
        String entries = git(repository, "worktree", "list", "--porcelain", "-z");
        for (String entry : entries.split("\u0000\u0000", -1)) {
            var fields = List.of(entry.split("\u0000", -1));
            if (!fields.getFirst().equals("worktree " + target)) {
                continue;
            }
            if (!fields.contains("branch refs/heads/" + branch(issue))) {
                throw new IOException("Registered worktree does not own the expected task branch: " + target);
            }
            return true;
        }
        return false;
    }

    private String fetch(String branch) throws IOException, InterruptedException {
        git(repository, "fetch", "--no-tags", "--no-recurse-submodules", "origin", "refs/heads/" + branch);
        String commit = git(repository, "rev-parse", "--verify", "FETCH_HEAD^{commit}").strip();
        if (!commit.matches("[0-9a-f]{40}|[0-9a-f]{64}")) {
            throw new IOException("Git did not return a commit OID");
        }
        return commit;
    }

    private static void requireIssue(int issue) {
        if (issue <= 0) {
            throw new IllegalArgumentException("Issue number must be positive");
        }
    }

    private static String git(Path directory, String... args) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null", "-C", directory.toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command)
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        Process process = builder.start();
        long deadline = System.nanoTime() + COMMAND_TIMEOUT.toNanos();
        var output = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                return stream.readNBytes(OUTPUT_LIMIT + 1);
            }
        });
        Thread.ofVirtual().start(output);
        try {
            byte[] bytes = output.get(COMMAND_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
            if (bytes.length > OUTPUT_LIMIT) {
                throw new IOException("Git output exceeded limit");
            }
            if (!process.waitFor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                throw new IOException("Git command timed out");
            }
            if (process.exitValue() != 0) {
                throw new IOException("Git command failed: " + args[0] + " (exit " + process.exitValue() + ")");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (TimeoutException e) {
            throw new IOException("Git command timed out", e);
        } catch (ExecutionException e) {
            throw new IOException("Could not read Git output", e);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            output.cancel(true);
        }
    }
}
