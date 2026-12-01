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
import org.jspecify.annotations.Nullable;

/** Default-off, single-slot scheduling for new approvals. All execution uses the supervised pipeline. */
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
    private final Clock clock;
    private final PrintStream out;
    private final PrintStream err;
    private final Map<String, Instant> due = new HashMap<>();
    private final Map<String, String> bases = new HashMap<>();
    private @Nullable String dockerScope;
    private @Nullable Disabled disabled;
    private @Nullable GithubDispatch selected;

    GithubDispatchLoop(Path file, GithubConfig.Snapshot snapshot, GithubApi api, GithubGit git, DockerWorker docker,
            Clock clock, PrintStream out, PrintStream err) {
        this.file = file;
        this.snapshot = snapshot;
        this.settings = Objects.requireNonNull(snapshot.config().dispatch());
        this.api = api;
        this.git = git;
        this.docker = docker;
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
        new LocalWorker(docker, err).runGithub(database, this::next,
                (queue, claim) -> Objects.requireNonNull(selected).execute(queue, claim), this::settled);
    }

    private TaskQueue.Claim next(TaskQueue queue, String owner)
            throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        if (dockerScope == null) {
            dockerScope = docker.automaticFingerprint();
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
                if (next.isAfter(now)) {
                    Duration wait = Duration.between(now, next);
                    Thread.sleep(wait.compareTo(CHECK_INTERVAL) < 0 ? wait : CHECK_INTERVAL);
                    continue;
                }
                docker.sweepIfDue();
                try {
                    var claim = scan(queue, store, intake, scope, owner, now);
                    if (claim != null) {
                        return claim;
                    }
                } catch (Disabled e) {
                    throw e;
                } catch (IOException | SQLException | TaskQueue.Refusal e) {
                    GithubCli.report(e, err);
                    var retry = GithubCli.retryAt(clock, e);
                    due.replaceAll((repo, at) -> at.isAfter(retry) ? at : retry);
                }
            }
        } catch (Disabled e) {
            store.revokeAutomatic(scope);
            throw e;
        }
    }

    private TaskQueue.@Nullable Claim scan(TaskQueue queue, GithubStore store, GithubIntake intake, String scope, String owner,
            Instant now) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        List<GithubIntake.Repository> repositories;
        var catalogLock = queue.lockGithub();
        try (catalogLock) {
            repositories = intake.resolve();
        }
        var ordered = repositories.stream().filter(repo -> due.containsKey(repo.configured()))
                .sorted(Comparator.comparing((GithubIntake.Repository repo) -> due.get(repo.configured()))
                        .thenComparing(GithubIntake.Repository::configured)).toList();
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
                if (!ready.isEmpty()) {
                    var claim = claim(queue, store, intake, repo, ready.getFirst(), since, owner);
                    if (claim != null) {
                        return claim;
                    }
                }
            }
        }
        return null;
    }

    // Called with both locks. The digest covers exactly the new batch, not older manual-only approvals.
    private TaskQueue.@Nullable Claim claim(TaskQueue queue, GithubStore store, GithubIntake intake,
            GithubIntake.Repository repo, int thread, Instant since, String owner)
            throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var batch = store.ready(repo.id(), thread, clock.instant(), since);
        if (batch == null) {
            return null;
        }
        var fresh = intake.refresh(repo, thread, since);
        if (!batch.equals(fresh)) {
            return null;
        }
        var dispatch = new GithubDispatch(api, git, docker, Objects.requireNonNull(bases.get(repo.configured())),
                settings.verification(), err);
        dispatch.scope(repo, thread, store);
        verifyLocal();
        var claim = store.handoffAutomatic(batch, owner, clock.instant(), since);
        if (claim != null) {
            dispatch.automatic(task -> GithubCli.revalidate(queue, intake, repo, thread, task, batch.digest()), this::verifyLocal);
            selected = dispatch;
        }
        return claim;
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
            var reason = e instanceof Disabled stopped ? stopped
                    : new Disabled("automatic Docker or staged credentials no longer verifiable; review and restart the loop");
            disabled = reason;
            throw reason;
        }
    }

    private void settled(TaskQueue queue, TaskQueue.Task task) throws IOException, SQLException, TaskQueue.Refusal {
        var status = queue.status(task.id());
        boolean success = task.state() == TaskQueue.State.SUCCEEDED;
        out.println(success ? status.result()
                : PiRpc.JSON.createObjectNode().put("task", task.id().toString()).put("state", task.state().name()));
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
        return GithubStore.hash(snapshot.fingerprint() + "\n" + dockerScope);
    }
}
