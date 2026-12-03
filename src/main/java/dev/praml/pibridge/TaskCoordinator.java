package dev.praml.pibridge;

import dev.praml.pibridge.TaskStore.Checkpoint;
import dev.praml.pibridge.TaskStore.Execution;
import dev.praml.pibridge.TaskStore.State;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Foreground owner of one native task attempt. The caller supplies only trusted local assignments.
 */
final class TaskCoordinator implements AutoCloseable {
    private static final java.util.Set<Path> OWNED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final String LOCAL_ONLY = "Work locally only. Do not push, merge, or create a pull request.\n\n";
    private static final String RECOVERY = """
            Continue the existing task from this session and its existing checkout.
            Inspect the current state before acting. Do not restart the original assignment from scratch
            or repeat a completed operation. If the result of an earlier operation is unclear, stop.
            """;

    record Config(Path clonePath, String repository, long repositoryId, String defaultBranch, Path pi, Path agentDir,
                  NativePiRunner.Profile profile) {
        Config {
            if (!repository.matches("[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+") || repositoryId <= 0) {
                throw new IllegalArgumentException("Expected a GitHub repository and numeric ID");
            }
            repository = repository.toLowerCase(Locale.ROOT);
        }

        String binding() throws IOException {
            var fields = List.of(clonePath.toRealPath().toString(), repository, Long.toString(repositoryId), defaultBranch, pi
                    .toRealPath()
                    .toString(), agentDir.toRealPath().toString(), profile.provider(), profile.model(), profile.thinking());
            return PiRpc.JSON.writeValueAsString(fields);
        }
    }

    @FunctionalInterface
    interface PullRequests {
        @Nullable Long find(Config config, String branch) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface Authorization {
        void verify() throws IOException, InterruptedException;
    }

    private record IssueRun(IssueAssignment event, Authorization authorization, NativeQuota.@Nullable Policy policy) {
    }

    private record QuotaRun(NativeQuota.Policy policy, String binding, NativeQuota.@Nullable Wait previous) {
    }

    private static final class PromptAuthorizationFailure extends IOException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        PromptAuthorizationFailure(Exception cause) {
            super("Could not verify issue approval at the Pi prompt fence: " + cause.getMessage(), cause);
        }
    }

    private final Path root;
    private final FileChannel lock;
    private final TaskStore store;
    private final WorktreeManager worktrees;
    private final NativePiRunner runner;
    private final Config config;
    private final PullRequests remote;
    private final String boot;
    private final Clock clock;
    private final DoubleSupplier jitter;

    static TaskCoordinator open(Path root, Config config, PullRequests remote) throws IOException, SQLException {
        return open(root, config, remote, Clock.systemUTC(), Math::random);
    }

    static TaskCoordinator open(Path root,
            Config config,
            PullRequests remote,
            Clock clock,
            DoubleSupplier jitter) throws IOException, SQLException {
        var privateMode = PosixFilePermissions.fromString("rwx------");
        boolean canonical = root.isAbsolute() && root.equals(root.toRealPath());
        if (!canonical || !Files.isDirectory(root) || !Files.getPosixFilePermissions(root).equals(privateMode)) {
            throw new IOException("Coordinator root must be a canonical private 0700 directory");
        }
        var fileMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        var file = root.resolve("coordinator.lock");
        var options = java.util.Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        // POSIX may release all of a process's locks on this inode when *any* of its channels closes.
        if (!OWNED.add(root)) {
            throw new IOException("Another v2 coordinator owns this installation");
        }
        try {
            var lock = FileChannel.open(file, options, fileMode);
            try {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || lock.tryLock() == null) {
                    throw new IOException("Another v2 coordinator owns this installation");
                }
                // Never replace/unlink the lock inode, even after shutdown or a failed startup.
                return new TaskCoordinator(root, config, remote, lock, clock, jitter);
            } catch (IOException | SQLException | RuntimeException e) {
                lock.close();
                throw e;
            }
        } catch (IOException | SQLException | RuntimeException e) {
            OWNED.remove(root);
            if (e instanceof OverlappingFileLockException) {
                throw new IOException("Another v2 coordinator owns this installation", e);
            }
            throw e;
        }
    }

    private TaskCoordinator(Path root,
            Config config,
            PullRequests remote,
            FileChannel lock,
            Clock clock,
            DoubleSupplier jitter) throws IOException, SQLException {
        this.clock = clock;
        this.jitter = jitter;
        this.root = root;
        this.lock = lock;
        this.config = config;
        this.remote = remote;
        boot = UUID.fromString(Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).strip()).toString();
        Path database = root.resolve("tasks.sqlite");
        if (Files.exists(database, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(database, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular v2 database file");
        }
        store = new TaskStore(database);
        try {
            store.bindInstallation(config.binding());
            var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Path sessions = Files.createDirectories(root.resolve("sessions"), mode);
            worktrees = new WorktreeManager(config.clonePath(), root.resolve("worktrees"));
            runner = new NativePiRunner(config.pi(), config.agentDir(), sessions, Duration.ofHours(1));
        } catch (IOException | SQLException | RuntimeException e) {
            store.close();
            throw e;
        }
    }

    TaskStore store() {
        return store; // Callers hold this coordinator's installation lock.
    }

    boolean stage(int issue, IssueAssignment event) throws IOException, SQLException, InterruptedException {
        checkShutdown();
        worktrees.verifyOrigin(config.repository());
        return store.stageIssue(config.repository(), issue, worktrees.branch(issue), worktrees.path(issue), event);
    }

    TaskStore.Task runIssue(int issue,
            IssueAssignment event,
            Authorization authorization,
            boolean confirmedStopped,
            NativeQuota.@Nullable Policy policy) throws IOException, SQLException, InterruptedException, RpcFailure {
        return run(issue, null, confirmedStopped, new IssueRun(event, authorization, policy));
    }

    TaskStore.Task run(int issue,
            @Nullable String submission,
            boolean confirmedStopped) throws IOException, SQLException, InterruptedException, RpcFailure {
        return run(issue, submission, confirmedStopped, null);
    }

    private TaskStore.Task run(int issue,
            @Nullable String submission,
            boolean confirmedStopped,
            @Nullable IssueRun issueRun) throws IOException, SQLException, InterruptedException, RpcFailure {
        checkShutdown();
        worktrees.verifyOrigin(config.repository());
        Execution execution;
        if (submission != null) {
            if (submission.isBlank() || submission.length() > PiBridge.PROMPT_LIMIT) {
                throw new IllegalArgumentException("Expected a bounded nonempty submission");
            }
            execution = store.enqueue(config.repository(), issue, worktrees.branch(issue), worktrees.path(issue), submission);
        } else {
            var task = store.find(config.repository(), issue).orElseThrow(() -> new IOException("No submitted task for this issue"));
            execution = store.execution(task.id());
        }
        var task = execution.task();
        State state = task.state();
        verifyTask(task, issue);
        var event = store.latestIssueEvent(task.id()).orElse(null);
        if ((issueRun == null && event != null) || (issueRun != null && !issueRun.event().equals(event))) {
            throw new IOException("GitHub task requires fresh authorization for its recorded event");
        }
        if (state == State.CLOSED || state == State.CLEANUP_PENDING || (state == State.DONE && task.prNumber() != null)) {
            return task; // Cleanup/review are not coordinator responsibilities.
        }
        if (List.of(State.WAITING_BUDGET, State.WAITING_INPUT, State.REVIEWING).contains(state)) {
            throw new IOException("Task state belongs to another workflow");
        }
        if (state == State.PREPARING || state == State.STARTING || state == State.RUNNING) {
            confirmQuiescence(execution, confirmedStopped);
        }
        Long pr = remote.find(config, task.branch());
        if (pr != null) {
            return advance(execution, State.DONE, execution.base(), null, 0, execution.continuations(), task.sessionPath(), pr).task();
        }
        if (state == State.DONE || state == State.FAILED || state == State.RECOVERY_REQUIRED) {
            return task;
        }
        var profile = event == null ? config.profile() : event.options().profile();
        var policy = issueRun == null ? null : issueRun.policy();
        if (policy != null && !policy.supports(profile)) {
            policy = null;
        }
        var previous = store.quota(task.id());
        boolean quotaResume = state == State.WAITING_QUOTA;
        if (quotaResume && (policy == null || previous == null)) {
            throw new IOException("Native quota checkpoint requires its original policy");
        }
        var quota = policy == null ? null : new QuotaRun(policy, policy.binding(), previous);
        if (previous != null) {
            if (!quotaResume) {
                // A crash after leaving the waiting fence is not a new quota rejection.
                var checkpoint = new Checkpoint(execution.base(), null, 0, execution.continuations(), task.sessionPath(), null);
                return store.advance(execution, State.RECOVERY_REQUIRED, checkpoint).task();
            }
            if (quota == null || !quota.binding().equals(previous.binding()) || !policyMatches(quota, previous)) {
                throw new IOException("Native quota account or policy changed");
            }
            if (clock.millis() < previous.due()) {
                return task;
            }
        }
        if (store.hasOtherUnsettled(task.id())) {
            throw new IOException("Reconcile the other interrupted task before launching Pi");
        }
        if (worktrees.remoteBranchExists(issue)) {
            throw new IOException("Remote task branch exists without a verified PR; inspect before continuing");
        }
        switch (state) {
            case PENDING -> {
                var base = worktrees.plan(issue, config.defaultBranch());
                execution = advance(execution, State.PREPARING, base, boot, 0, 0, null, null);
                worktrees.prepare(issue, base);
            }
            case PREPARING -> {
                String base = requiredBase(execution);
                execution = advance(execution, State.PREPARING, base, boot, 0, 0, null, null);
                worktrees.prepare(issue, base);
            }
            case READY, FOLLOW_UP, STARTING, RUNNING, INTERRUPTED, WAITING_QUOTA ->
                    worktrees.verifyRecoveryBase(issue, requiredBase(execution));
            default -> throw new IOException("Task state belongs to another workflow");
        }
        if (state == State.PENDING || state == State.PREPARING) {
            execution = advance(execution, State.READY, execution.base(), null, 0, 0, null, null);
            // Preparation may take minutes. Re-read remote evidence before the first prompt.
            Long discovered = remote.find(config, task.branch());
            if (discovered != null) {
                return advance(execution, State.DONE, execution.base(), null, 0, 0, null, discovered).task();
            }
            if (worktrees.remoteBranchExists(issue)) {
                throw new IOException("Remote task branch appeared during preparation; inspect before continuing");
            }
        }
        Path resume = task.sessionPath() == null ? null : Path.of(task.sessionPath());
        boolean newFollowUp = event != null && event.followUp() && !event.fenced();
        if ((newFollowUp || quotaResume) && resume == null) {
            throw new IOException("No recorded Pi session for continuation");
        }
        if (resume != null && !continuable(execution, resume, issue, newFollowUp, quotaResume ? previous : null)) {
            var evidence = new Checkpoint(execution.base(), null, 0, execution.continuations(), task.sessionPath(), null);
            var blocked = store.advance(execution, State.RECOVERY_REQUIRED, evidence);
            return blocked.task();
        }
        if (state == State.RUNNING && resume == null) {
            throw new IOException("Missing durable Pi prompt fence");
        }
        if (issueRun != null) {
            issueRun.authorization().verify();
        }
        String assignment = event == null ? execution.prompt() : event.prompt();
        String prompt = resume == null ? assignment : RECOVERY;
        if (newFollowUp && event != null) {
            prompt = event.prompt();
        }
        boolean reuseSlot = state == State.STARTING || state == State.INTERRUPTED;
        boolean recovery = resume != null && !newFollowUp && !quotaResume;
        var authorization = issueRun == null ? null : issueRun.authorization();
        return execute(issue, execution, resume, reuseSlot, profile, prompt, recovery, authorization, quota);
    }

    private static boolean policyMatches(QuotaRun quota, NativeQuota.Wait previous) {
        return quota.policy().account().equals(previous.account()) && previous.retries() < quota.policy().maxRetries();
    }

    private boolean continuable(Execution execution,
            Path session,
            int issue,
            boolean followUp,
            NativeQuota.@Nullable Wait quota) throws IOException {
        if ((quota == null && execution.continuations() != 0) || !Files.exists(session, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        Path checkout = worktrees.path(issue);
        var id = execution.task().id();
        if (quota != null) {
            String expected = quota.transcript();
            return expected != null && expected.equals(runner.providerCheckpoint(checkout, id, session, false));
        }
        return followUp ? runner.hasCompletedTurn(checkout, id, session) : runner.canContinue(checkout, id, session);
    }

    private TaskStore.Task execute(int issue,
            Execution execution,
            @Nullable Path resume,
            boolean reuseEmptySlot,
            NativePiRunner.Profile profile,
            String prompt,
            boolean recovery,
            @Nullable Authorization authorization,
            @Nullable QuotaRun quota) throws SQLException, IOException, InterruptedException, RpcFailure {
        checkShutdown();
        var task = execution.task();
        String base = requiredBase(execution);
        int count = execution.continuations();
        var starting = advance(execution, State.STARTING, base, boot, 0, count, task.sessionPath(), null);
        var previous = quota == null ? null : quota.previous();
        var reservation = previous == null ? null : previous.reserve();
        try (var attempt = quota == null ? null : new NativeQuota.Attempt(root, quota.policy(), previous)) {
            int nextCount = count + (recovery ? 1 : 0);
            NativePiRunner.PromptFence fence = (session, pid) -> {
                verifyAtFence(authorization);
                try {
                    var checkpoint = new Checkpoint(base, boot, pid, nextCount, session.toString(), null);
                    store.advance(starting, State.RUNNING, checkpoint, reservation);
                } catch (SQLException e) {
                    throw new IOException("Could not durably fence the Pi prompt", e);
                }
            };
            Path checkout = worktrees.path(issue);
            var mode = NativePiRunner.Mode.CODING;
            var result = runner.run(checkout, task.id(), resume, profile, mode, LOCAL_ONLY + prompt, reuseEmptySlot, fence, attempt);
            // NativePiRunner returns only after RPC shutdown and observed process cleanup.
            var current = store.execution(task.id());
            State next = result.outcome() == NativePiRunner.Outcome.COMPLETED ? State.DONE : State.FAILED;
            var checkpoint = new Checkpoint(base, null, 0, current.continuations(), current.task().sessionPath(), null);
            if (attempt != null && quota != null && result.settledError()) {
                var signal = attempt.signal();
                if (signal != null) {
                    int retries = reservation == null ? 0 : reservation.retries();
                    Path session = result.session();
                    String transcript = null;
                    if (retries < quota.policy().maxRetries() && session != null) {
                        transcript = runner.providerCheckpoint(checkout, task.id(), session, true);
                        if (transcript != null) {
                            next = State.WAITING_QUOTA;
                        }
                    }
                    var wait = NativeQuota.schedule(quota.policy(), quota.binding(), signal, retries, clock, jitter, transcript);
                    return store.advance(current, next, checkpoint, wait).task();
                }
            }
            return store.advance(current, next, checkpoint).task();
        } catch (RpcFailure e) {
            if (e.kind == RpcFailure.Kind.CANCELLED && e.getSuppressed().length == 0) {
                markInterrupted(task.id(), base);
            }
            throw e;
        } catch (PromptAuthorizationFailure e) {
            if (e.getSuppressed().length == 0) {
                // The prompt was never sent and PiRpc confirmed cleanup of the observed tree.
                if (previous == null) {
                    markInterrupted(task.id(), base);
                } else {
                    var checkpoint = new Checkpoint(base, null, 0, count, task.sessionPath(), null);
                    store.advance(starting, State.WAITING_QUOTA, checkpoint);
                }
            }
            throw e;
        }
    }

    private static void verifyAtFence(@Nullable Authorization authorization) throws IOException {
        if (authorization != null) {
            try {
                authorization.verify();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PromptAuthorizationFailure(e);
            } catch (IOException e) {
                throw new PromptAuthorizationFailure(e);
            }
        }
    }

    private void markInterrupted(UUID id, String base) throws SQLException {
        boolean interrupted = Thread.interrupted();
        try {
            var current = store.execution(id);
            advance(current, State.INTERRUPTED, base, null, 0, current.continuations(), current.task().sessionPath(), null);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void confirmQuiescence(Execution execution, boolean confirmedStopped) throws IOException {
        if (execution.boot() == null) {
            throw new IOException("Interrupted launch lacks a boot identity");
        }
        if (boot.equals(execution.boot())) {
            if (execution.pid() > 0 && ProcessHandle.of(execution.pid()).map(ProcessHandle::isAlive).orElse(false)) {
                throw new IOException("Previous Pi PID may still be alive; refusing to continue");
            }
            if (!confirmedStopped) {
                throw new IOException("Same-boot crash: verify Git, Pi and all task descendants have stopped before confirming recovery");
            }
        }
    }

    private void verifyTask(TaskStore.Task task, int issue) throws IOException {
        if (!task.branch().equals(worktrees.branch(issue)) || !task.worktree().equals(worktrees.path(issue).toString())) {
            throw new IOException("Persisted task checkout does not match this installation");
        }
    }

    private static String requiredBase(Execution execution) throws IOException {
        String base = execution.base();
        if (base == null) {
            throw new IOException("Task has no persisted worktree preparation intent");
        }
        return base;
    }

    private static void checkShutdown() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Coordinator stopping");
        }
    }

    private Execution advance(Execution current,
            State next,
            @Nullable String base,
            @Nullable String bootId,
            long pid,
            int continuations,
            @Nullable String session,
            @Nullable Long pr) throws SQLException {
        return store.advance(current, next, new Checkpoint(base, bootId, pid, continuations, session, pr));
    }

    static String verifyGithubRepository(GithubApi api, Config config) throws IOException, InterruptedException {
        String repo = "/repos/" + config.repository();
        var repository = api.get(repo);
        if (!matchesId(repository, config.repositoryId()) || !config
                .repository()
                .equalsIgnoreCase(repository.path("full_name").stringValue("")) || !config
                .defaultBranch()
                .equals(repository.path("default_branch").stringValue(null))) {
            throw new IOException("Configured GitHub repository identity or default branch changed");
        }
        return repo;
    }

    static @Nullable Long findPullRequest(GithubApi api, Config config, String branch) throws IOException, InterruptedException {
        String repo = verifyGithubRepository(api, config);
        String owner = config.repository().substring(0, config.repository().indexOf('/'));
        String scope = URLEncoder.encode(owner + ":" + branch, StandardCharsets.UTF_8);
        var prs = api.pages(repo + "/pulls?state=all&per_page=100&head=" + scope, "/repositories/" + config.repositoryId() + "/pulls");
        Long found = null;
        for (var pr : prs) {
            var head = pr.path("head");
            var base = pr.path("base");
            var number = pr.path("number");
            long id = config.repositoryId();
            boolean sameRepository = matchesId(head.path("repo"), id) && matchesId(base.path("repo"), id);
            boolean sameRefs = branch.equals(head.path("ref").stringValue(null)) && config
                    .defaultBranch()
                    .equals(base.path("ref").stringValue(null));
            boolean validNumber = number.isIntegralNumber() && number.canConvertToLong() && number.longValue() > 0;
            boolean knownState = List.of("open", "closed").contains(pr.path("state").stringValue(""));
            if (!sameRepository || !sameRefs || !validNumber || !knownState) {
                throw new IOException("Ambiguous GitHub pull request identity");
            }
            if (found != null && !Objects.equals(found, number.longValue())) {
                throw new IOException("More than one pull request uses the task branch");
            }
            found = number.longValue();
        }
        return found;
    }

    private static boolean matchesId(JsonNode node, long id) {
        var value = node.path("id");
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() == id;
    }

    @Override
    public void close() throws IOException, SQLException {
        if (lock.isOpen()) {
            try (lock) {
                store.close();
            } finally {
                OWNED.remove(root);
            }
        }
    }
}
