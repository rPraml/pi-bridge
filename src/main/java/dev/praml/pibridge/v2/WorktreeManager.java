package dev.praml.pibridge.v2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Owns only issue-specific worktrees and local branches. The repository and root
 * are trusted administrator configuration; issue numbers are the only untrusted
 * input used to derive filesystem paths. Never executes repository code.
 * <p>
 * The coordinator must hold the task lock and ensure that Pi and its descendants
 * have stopped before calling cleanup. Remote Git branches are never deleted.
 */
public final class WorktreeManager {
    private static final Duration COMMAND_TIMEOUT = Duration.ofMinutes(2);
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
        requireIssue(issue);
        if (!defaultBranch.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}") || defaultBranch.contains("..") || defaultBranch.startsWith("-") || defaultBranch.endsWith("/") || defaultBranch.contains("//")) {
            throw new IllegalArgumentException("Invalid default branch");
        }
        Path target = path(issue);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Worktree already exists: " + target);
        }
        git("fetch", "--no-tags", "origin", defaultBranch);
        git("worktree", "add", "-b", branch(issue), target.toString(), "FETCH_HEAD");
        return target;
    }

    /**
     * Destructive cleanup is intentional: once GitHub confirms the PR is closed,
     * including unmerged closure, remote state wins. Do NOT call for open PRs.
     */
    public void cleanup(int issue, boolean prConfirmedClosed, boolean agentFullyStopped) throws IOException, InterruptedException {
        requireIssue(issue);
        if (!prConfirmedClosed || !agentFullyStopped) {
            throw new IllegalStateException("Cleanup requires confirmed closed PR and stopped agent tree");
        }
        Path target = path(issue);
        // Verify Git itself recognizes the exact worktree; never rm -rf arbitrary paths.
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            String listed = git("worktree", "list", "--porcelain");
            if (listed.lines().noneMatch(s -> s.equals("worktree " + target))) {
                throw new IOException("Target is not a registered worktree: " + target);
            }
            git("worktree", "remove", "--force", target.toString());
        }
        // A missing branch is already clean. Do not touch remote refs.
        if (gitExit("show-ref", "--verify", "--quiet", "refs/heads/" + branch(issue)) == 0) {
            git("branch", "-D", branch(issue));
        }
    }

    private static void requireIssue(int issue) {
        if (issue <= 0) {
            throw new IllegalArgumentException("Issue number must be positive");
        }
    }

    private String git(String... args) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder();
        var command = new java.util.ArrayList<String>();
        command.add("git");
        command.add("-C");
        command.add(repository.toString());
        command.addAll(List.of(args));
        pb.command(command).redirectErrorStream(true);
        Process p = pb.start();
        // Git's output is bounded here to avoid unbounded memory use.
        byte[] bytes;
        try (var stream = p.getInputStream()) {
            bytes = stream.readNBytes(65537);
        }
        if (bytes.length > 65536) {
            p.destroyForcibly();
            throw new IOException("Git output exceeded limit");
        }
        if (!p.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            throw new IOException("Git command timed out");
        }
        String output = new String(bytes, StandardCharsets.UTF_8);
        if (p.exitValue() != 0) {
            throw new IOException("Git command failed (" + p.exitValue() + "): " + output);
        }
        return output;
    }

    private int gitExit(String... args) throws IOException, InterruptedException {
        var cmd = new java.util.ArrayList<String>(List.of("git", "-C", repository.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!p.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            throw new IOException("Git status command timed out");
        }
        return p.exitValue();
    }
}
