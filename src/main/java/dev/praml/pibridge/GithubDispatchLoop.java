package dev.praml.pibridge;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Default-off, single-slot scheduling for new approvals. All execution uses the supervised pipeline.
 */
final class GithubDispatchLoop {
    static final class Disabled extends IOException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        Disabled(String message) {
            super(message);
        }
    }

    private static final Duration CHECK_INTERVAL = Duration.ofSeconds(5);
    private final Path file;
    private final GithubConfig.Snapshot snapshot;
    private final GithubConfig.Dispatch settings;
    private final GithubApi api;
    private final GithubGit git;
    private final DockerWorker docker;
    private final Path quotaRegistry;
    private final String quotaGroup;
    private final @Nullable Path quotaRoot;
    private final boolean fallback;
    private final Clock clock;
    private final PrintStream out;
    private final PrintStream err;
    private final Map<String, Instant> due = new HashMap<>();
    private final Map<String, String> bases = new HashMap<>();
    private Instant nextQuotaScan = Instant.MIN;
    private @Nullable String dockerScope;
    private @Nullable String queueRegistration;
    private @Nullable Disabled disabled;
    private @Nullable GithubDispatch selected;

    GithubDispatchLoop(Path file,
            GithubConfig.Snapshot snapshot,
            GithubApi api,
            GithubGit git,
            DockerWorker docker,
            Path quotaRegistry,
            String quotaGroup,
            @Nullable Path quotaRoot,
            Clock clock,
            PrintStream out,
            PrintStream err) {
        this.file = file;
        this.snapshot = snapshot;
        this.settings = Objects.requireNonNull(snapshot.config().dispatch());
        this.api = api;
        this.git = git;
        this.docker = docker;
        this.quotaRegistry = quotaRegistry;
        this.quotaGroup = quotaGroup;
        this.quotaRoot = snapshot.config().quotaAvailability() ? quotaRoot : null;
        this.fallback = this.quotaRoot != null && snapshot.config().quotaContinuationFallback();
        this.clock = clock;
        this.out = out;
        this.err = err;
        snapshot.config().sections().values().forEach(section -> bases.putAll(section.automaticBases()));
        bases.keySet().forEach(slug -> due.put(slug, Instant.MIN));
    }

    static GithubConfig.Snapshot enabled(Path file) throws IOException {
        GithubConfig.Snapshot snapshot;
        try {
            snapshot = GithubConfig.trusted(file);
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            throw new Disabled("automatic GitHub dispatch requires valid administrator-controlled YAML (see GITHUB.md)");
        }
        var config = snapshot.config();
        if (!config.riskAccepted()) {
            throw new Disabled("automatic GitHub dispatch is disabled without local automatic-dispatch-risk-acceptance (see GITHUB.md)");
        }
        if (config.dispatch() == null || config.sections().values().stream().allMatch(s -> s.automaticBases().isEmpty())) {
            throw new Disabled("automatic GitHub dispatch requires a local execution profile and an opted-in repository (see GITHUB.md)");
        }
        return snapshot;
    }

    void run(QueueDatabase database) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        if (quotaRoot != null && !fallback) {
            err.println("pi-bridge: no supported non-generation Codex quota check; suspended tasks will not send model requests");
        }
        new LocalWorker(docker, err).runGithub(database, (queue, owner) -> next(database, queue, owner), (queue, claim) -> Objects
                .requireNonNull(selected)
                .execute(queue, claim), this::settled);
    }

    private TaskQueue.Claim next(QueueDatabase database,
            TaskQueue queue,
            String owner) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        if (dockerScope == null) {
            dockerScope = docker.automaticFingerprint();
            String registration = GithubCli.queueRegistration(database, docker);
            try {
                QuotaRegistry.bind(quotaRegistry, quotaGroup, registration, true);
            } catch (IOException | SecurityException e) {
                throw new Disabled("cannot register the automatic quota group; use the existing account queue and private registry");
            }
            queueRegistration = registration;
        }
        var store = new GithubStore(queue);
        String scope = scope();
        var intake = new GithubIntake(snapshot.config(), api, store, clock);
        try {
            while (true) {
                verifyLocal();
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                var now = clock.instant();
                var next = due.values().stream().min(Instant::compareTo).orElseThrow();
                if (fallback && nextQuotaScan.isBefore(next)) {
                    next = nextQuotaScan;
                }
                if (next.isAfter(now)) {
                    Duration wait = Duration.between(now, next);
                    Thread.sleep(wait.compareTo(CHECK_INTERVAL) < 0 ? wait : CHECK_INTERVAL);
                    continue;
                }
                docker.sweepIfDue();
                try {
                    if (fallback && !nextQuotaScan.isAfter(now)) {
                        nextQuotaScan = now.plus(CHECK_INTERVAL);
                        var id = queue.transaction(false, c -> QuotaState.nextAutomatic(c, quotaGroup, now));
                        if (id != null) {
                            var resumed = continueTask(queue, store, intake, id, owner);
                            if (resumed != null) {
                                return resumed;
                            }
                        }
                    }
                    if (due.values().stream().anyMatch(at -> !at.isAfter(now))) {
                        var claim = scan(queue, store, intake, scope, owner, now);
                        if (claim != null) {
                            return claim;
                        }
                    }
                } catch (Disabled e) {
                    throw e;
                } catch (IOException | SQLException | TaskQueue.Refusal e) {
                    GithubCli.report(e, err);
                    var retry = GithubCli.retryAt(clock, e);
                    due.replaceAll((repo, at) -> at.isAfter(retry) ? at : retry);
                    if (nextQuotaScan.isBefore(retry)) {
                        nextQuotaScan = retry;
                    }
                }
            }
        } catch (Disabled e) {
            store.revokeAutomatic(scope);
            throw e;
        }
    }

    private TaskQueue.@Nullable Claim scan(TaskQueue queue,
            GithubStore store,
            GithubIntake intake,
            String scope,
            String owner,
            Instant now) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        List<GithubIntake.Repository> repositories;
        var catalogLock = queue.lockGithub();
        try (catalogLock) {
            repositories = intake.resolve();
        }
        var ordered = repositories
                .stream()
                .filter(repo -> due.containsKey(repo.configured()))
                .sorted(Comparator
                        .comparing((GithubIntake.Repository repo) -> due.get(repo.configured()))
                        .thenComparing(GithubIntake.Repository::configured))
                .toList();
        for (var repo : ordered) {
            if (Objects.requireNonNull(due.get(repo.configured())).isAfter(now)) {
                break;
            }
            verifyLocal();
            var lock = queue.lockGithub();
            try (lock) {
                if (!repo.path().equalsIgnoreCase("/repos/" + repo.configured())) {
                    throw new GithubDispatch.ScopeChanged("configured automatic repository is no longer canonical; review local scope");
                }
                var since = store.automaticSince(repo.id(), scope);
                intake.poll(repo);
                due.put(repo.configured(), clock.instant().plus(repo.policy().pollInterval()));
                if (since == null) {
                    var cutoff = api.serverTime(repo.path());
                    verifyLocal();
                    store.activateAutomatic(repo.id(), scope, cutoff);
                    continue;
                }
                var ready = store.readyThreads(repo.id(), clock.instant(), since);
                if (!ready.isEmpty() && queue.transaction(false, c -> QuotaState.available(c, quotaGroup, clock.millis()))) {
                    var claim = claim(queue, store, intake, repo, ready.getFirst(), since, owner);
                    if (claim != null) {
                        return claim;
                    }
                }
            } catch (GithubDispatch.ScopeChanged e) {
                // A stale pin in one repository must not hold up the others or consume its own approvals.
                err.println("pi-bridge: " + repo.configured() + ": " + e.getMessage() + "; review the local base pin and repository");
                due.put(repo.configured(), GithubCli.retryAt(clock, e));
            }
        }
        return null;
    }

    // Called with both locks. The digest covers exactly the new batch, not older manual-only approvals.
    private TaskQueue.@Nullable Claim claim(TaskQueue queue,
            GithubStore store,
            GithubIntake intake,
            GithubIntake.Repository repo,
            int thread,
            Instant since,
            String owner) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var batch = store.ready(repo.id(), thread, clock.instant(), since);
        if (batch == null) {
            return null;
        }
        var fresh = intake.refresh(repo, thread, since);
        if (!batch.equals(fresh)) {
            return null;
        }
        String base = Objects.requireNonNull(bases.get(repo.configured()));
        var dispatch = new GithubDispatch(api, git, docker, base, settings.verification(), err);
        dispatch.scope(repo, thread, store);
        verifyLocal();
        QuotaState.@Nullable Plan plan = null;
        if (quotaRoot != null) {
            String fingerprint = dispatch.fingerprint(quotaPolicy(repo));
            var slot = QuotaCheckpoint.newSlot(quotaRoot);
            plan = new QuotaState.Plan(slot.toString(), quotaGroup, repo.configured(), thread, batch.digest(), fingerprint, true);
        }
        var claim = store.handoffAutomatic(batch, owner, clock.instant(), since, quotaGroup, plan);
        if (claim != null) {
            configureAttempt(queue, intake, repo, thread, batch.digest(), dispatch, plan);
        }
        return claim;
    }

    private TaskQueue.@Nullable Claim continueTask(TaskQueue queue,
            GithubStore store,
            GithubIntake intake,
            UUID id,
            String owner) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var saved = queue.transaction(false, c -> QuotaState.read(c, id));
        if (saved == null) {
            return null;
        }
        var plan = saved.plan();
        var base = bases.get(plan.repository());
        var lock = queue.lockGithub();
        try (lock) {
            if (base != null) {
                try {
                    var repo = GithubCli.findIfPresent(intake, plan.repository());
                    if (repo != null) {
                        var dispatch = new GithubDispatch(api, git, docker, base, settings.verification(), err);
                        dispatch.scope(repo, plan.thread(), store);
                        verifyQuotaScope(repo, dispatch, plan);
                        if (intake.revalidate(repo, plan.thread(), id, plan.digest())) {
                            verifyQuotaScope(repo, dispatch, plan);
                            var claim = queue.transaction(true, c -> QuotaState.claim(c, id, saved, owner, clock.instant(), true));
                            if (claim != null) {
                                configureAttempt(queue, intake, repo, plan.thread(), plan.digest(), dispatch, plan);
                            }
                            return claim;
                        }
                    }
                } catch (GithubDispatch.ScopeChanged | DockerWorker.Failure ignored) {
                    // A stale pin or mismatched scope requires inspection, not another continuation.
                } catch (GithubApi.ApiException e) {
                    if (e.statusCode() != 404) {
                        throw e;
                    }
                }
            }
            queue.transaction(true, c -> {
                QuotaState.pause(c, id, "RESUME_AUTHORIZATION_OR_CONFIGURATION_CHANGED", clock.instant());
                return null;
            });
        }
        return null;
    }

    private void configureAttempt(TaskQueue queue,
            GithubIntake intake,
            GithubIntake.Repository repo,
            int thread,
            String digest,
            GithubDispatch dispatch,
            QuotaState.@Nullable Plan plan) {
        GithubDispatch.Authority approval = task -> GithubCli.revalidate(queue, intake, repo, thread, task, digest);
        dispatch.automatic(approval, plan == null ? this::verifyLocal : () -> verifyQuotaScope(repo, dispatch, plan), quotaGroup, clock);
        selected = dispatch;
    }

    private void verifyQuotaScope(GithubIntake.Repository repo, GithubDispatch dispatch, QuotaState.Plan plan) throws IOException {
        verifyLocal();
        if (quotaRoot == null || !quotaRoot.equals(Path.of(plan.slot()).getParent()) || !quotaGroup.equals(plan.group()) || !plan
                .fingerprint()
                .equals(dispatch.fingerprint(quotaPolicy(repo)))) {
            throw new GithubDispatch.ScopeChanged("automatic quota scope or Codex account changed");
        }
    }

    private String quotaPolicy(GithubIntake.Repository repo) {
        return GithubCli.policy(snapshot.config(), repo, quotaRegistry) + "\n" + quotaRoot + "\n" + quotaGroup;
    }

    private void verifyLocal() throws IOException {
        if (disabled != null) {
            throw disabled;
        }
        try {
            if (!enabled(file).fingerprint().equals(snapshot.fingerprint())) {
                throw new Disabled("automatic GitHub configuration changed; review and restart the loop");
            }
            if (!docker.automaticFingerprint().equals(dockerScope)) {
                throw new Disabled("automatic Docker or staged credential scope changed; review and restart the loop");
            }
        } catch (IOException | SecurityException e) {
            String message = "automatic Docker or staged credentials no longer verifiable; review and restart the loop";
            var reason = e instanceof Disabled stopped ? stopped : new Disabled(message);
            disabled = reason;
            throw reason;
        }
        try {
            QuotaRegistry.bind(quotaRegistry, quotaGroup, Objects.requireNonNull(queueRegistration), false);
        } catch (IOException | SecurityException e) {
            var reason = new Disabled("automatic quota group registration changed; review and restart the loop");
            disabled = reason;
            throw reason;
        }
    }

    private void settled(TaskQueue queue, TaskQueue.Task task) throws IOException, SQLException, TaskQueue.Refusal {
        var status = queue.status(task.id());
        boolean success = task.state() == TaskQueue.State.SUCCEEDED;
        out.println(success ? status.result() : PiRpc.JSON
                .createObjectNode()
                .put("task", task.id().toString())
                .put("state", task.state().name()));
        selected = null;
        if (!success && queue.publication(task.id()) != null) {
            err.println("pi-bridge: publication may be incomplete; use github reconcile for task " + task.id() + " before restarting");
            // Report the stop under the worker lock. The durable claim/intent is never replayed.
            if (disabled != null) {
                new GithubStore(queue).revokeAutomatic(scope());
            }
            throw new Disabled("automatic GitHub dispatch stopped after uncertain publication; no writes will be retried");
        }
    }

    private String scope() {
        return GithubStore.hash(snapshot.fingerprint() + "\n" + dockerScope + "\n" + quotaRegistry + "\n" + quotaGroup);
    }
}
