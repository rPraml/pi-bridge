package dev.praml.pibridge;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;

import static dev.praml.pibridge.PiRpc.JSON;

final class GithubCli {
    private static final Duration ERROR_DELAY = Duration.ofSeconds(30);

    private GithubCli() {
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        return run(args, env, out, err, Path.of("/usr/bin/docker"));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err, Path dockerCli) {
        return run(args, env, out, err, dockerCli, Clock.systemUTC());
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err, Path dockerCli, Clock clock) {
        try {
            if (args.length > 1 && List
                    .of("run", "resume")
                    .contains(args[1]) && !"owner-approved".equals(env.get("PI_BRIDGE_GITHUB_ACCEPT_RISK"))) {
                err.println("pi-bridge: GitHub dispatch is disabled without explicit owner acceptance (see GITHUB.md)");
                return 1;
            }
            require(args.length >= 4);
            String command = args[1];
            switch (command) {
                case "poll" -> require(args.length == 4 || (args.length == 5 && "--once".equals(args[4])));
                case "dispatch" -> require(args.length == 4);
                case "preview" -> require(args.length == 6);
                case "run" -> require((args.length == 10 || args.length == 11) && args[6].matches("[0-9a-f]{64}"));
                case "reconcile" -> require(args.length == 5);
                case "resume", "quota-check" -> require(args.length == 8 || args.length == 9);
                default -> throw new IllegalArgumentException();
            }
            var file = Path.of(args[2]);
            if ("dispatch".equals(command)) {
                var snapshot = GithubDispatchLoop.enabled(file);
                var settings = Objects.requireNonNull(snapshot.config().dispatch());
                var docker = DockerWorker.githubAutomatic(settings, env, dockerCli);
                var api = GithubApi.configure(env, clock);
                var git = new GithubGit(api, env.getOrDefault("PI_BRIDGE_GIT", "/usr/bin/git"));
                String group = env.get("PI_BRIDGE_QUOTA_GROUP");
                String registryValue = env.get("PI_BRIDGE_QUOTA_REGISTRY");
                if (group == null || !group.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") || registryValue == null) {
                    throw new GithubDispatchLoop.Disabled("automatic dispatch requires a quota group and registry (see GITHUB.md)");
                }
                Path registry;
                try {
                    registry = QuotaRegistry.directory(registryValue);
                } catch (IOException | SecurityException e) {
                    throw new GithubDispatchLoop.Disabled("automatic dispatch requires a canonical private quota registry (see GITHUB.md)");
                }
                var database = new QueueDatabase(Path.of(args[3]));
                String root = env.get("PI_BRIDGE_QUOTA_ROOT");
                Path quotaRoot = root == null ? null : Path.of(root);
                if (snapshot.config().quotaAvailability() && quotaRoot != null) {
                    QuotaCheckpoint.checkSlot(quotaRoot);
                }
                new GithubDispatchLoop(file, snapshot, api, git, docker, registry, group, quotaRoot, clock, out, err).run(database);
                return 0;
            }
            var database = new QueueDatabase(Path.of(args[3]));
            if ("resume".equals(command) || "quota-check".equals(command)) {
                return resume(args, env, out, err, dockerCli, file, database, clock, "quota-check".equals(command));
            }
            var config = GithubConfig.load(file);
            var api = GithubApi.configure(env, clock);
            if ("poll".equals(command)) {
                poll(config, database, api, clock, err, args.length == 5);
                return 0;
            }
            if ("reconcile".equals(command)) {
                var id = UUID.fromString(args[4]);
                var publication = new TaskQueue(database).publication(id);
                if (publication == null || config
                        .sections()
                        .values()
                        .stream()
                        .noneMatch(section -> section.repositories().contains(publication.slug().toLowerCase(Locale.ROOT)))) {
                    err.println("pi-bridge: no in-scope publication intent for this task");
                    return 1;
                }
                out.println(GithubDispatch.reconcile(api, publication, id));
                return 0;
            }
            int thread = Integer.parseInt(args[5]);
            require(thread > 0);
            String repository = args[4].toLowerCase(Locale.ROOT);
            if ("run".equals(command)) {
                String seconds = args.length == 11 ? args[9] : null;
                var docker = DockerWorker.github(args[8], env, seconds, dockerCli);
                var git = new GithubGit(api, env.getOrDefault("PI_BRIDGE_GIT", "/usr/bin/git"));
                var dispatch = new GithubDispatch(api, git, docker, args[7], args[args.length - 1], err);
                String digest = args[6];
                String slot = env.get("PI_BRIDGE_QUOTA_SLOT");
                String group = env.get("PI_BRIDGE_QUOTA_GROUP");
                String registryValue = env.get("PI_BRIDGE_QUOTA_REGISTRY");
                require((slot == null) == (group == null) && (group == null) == (registryValue == null));
                var registry = registryValue == null ? null : QuotaRegistry.directory(registryValue);
                var queue = new TaskQueue(database);
                ScopeCheck scope = (selected, number, store) -> {
                    dispatch.scope(selected, number, store);
                    if (slot == null || group == null || registry == null) {
                        return null;
                    }
                    require(group.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"));
                    var path = Path.of(slot);
                    QuotaCheckpoint.checkEmptySlot(path);
                    String fingerprint = dispatch.fingerprint(policy(config, selected, registry));
                    QuotaRegistry.bind(registry, group, queueRegistration(database, docker), true);
                    var intake = new GithubIntake(config, api, store, clock);
                    dispatch.resumable(id -> revalidate(queue, intake, selected, thread, id, digest), clock);
                    return new QuotaState.Plan(path.toString(), group, selected.configured(), thread, digest, fingerprint);
                };
                LocalWorker.GithubGate gate = (q, owner) -> claim(config, api, clock, repository, thread, digest, q, owner, scope);
                var task = new LocalWorker(docker, err).runGithub(database, gate, dispatch::execute);
                if (task == null) {
                    return notReady(err);
                }
                if (task.state() == TaskQueue.State.SUCCEEDED) {
                    out.println(new TaskQueue(database).status(task.id()).result());
                    return 0;
                }
                out.println(JSON.createObjectNode().put("task", task.id().toString()).put("state", task.state().name()));
                return task.state() == TaskQueue.State.WAITING_QUOTA ? 0 : 1;
            }
            var lock = database.lockGithub();
            try (lock) {
                var intake = new GithubIntake(config, api, new GithubStore(new TaskQueue(database)), clock);
                var batch = intake.refresh(find(intake, repository), thread);
                if (batch == null) {
                    return notReady(err);
                }
                // Explicit opt-in; JSON encodes control characters in untrusted text.
                out.println(JSON.createObjectNode().put("digest", batch.digest()).put("prompt", batch.prompt()));
                return 0;
            }
        } catch (DockerWorker.InvalidOptions e) {
            err.println("pi-bridge: " + e.getMessage());
            return 2;
        } catch (DockerWorker.Failure | GithubDispatchLoop.Disabled e) {
            err.println("pi-bridge: " + e.getMessage());
            return 1;
        } catch (IllegalArgumentException e) {
            err.println("pi-bridge: invalid GitHub configuration or command (see --help)");
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        } catch (TaskQueue.Refusal e) {
            err.println("pi-bridge: " + e.getMessage());
            return 1;
        } catch (IOException | SQLException | JacksonException | SecurityException e) {
            report(e, err);
            return 1;
        }
    }

    @FunctionalInterface
    private interface ScopeCheck {
        QuotaState.@Nullable Plan check(GithubIntake.Repository repository,
                int thread,
                GithubStore store) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException;
    }

    // The local adapter is used only by synthetic tests.
    static TaskQueue.@Nullable Claim claim(GithubConfig config,
            GithubApi api,
            Clock clock,
            String repository,
            int thread,
            String digest,
            TaskQueue queue,
            String owner) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        return claim(config, api, clock, repository, thread, digest, queue, owner, (selected, number, store) -> null);
    }

    private static TaskQueue.@Nullable Claim claim(GithubConfig config,
            GithubApi api,
            Clock clock,
            String repository,
            int thread,
            String digest,
            TaskQueue queue,
            String owner,
            ScopeCheck scope) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        // The isolated worker must already hold its worker lock. Release the intake lock before running Pi.
        var lock = queue.lockGithub();
        try (lock) {
            var store = new GithubStore(queue);
            var intake = new GithubIntake(config, api, store, clock);
            var selected = find(intake, repository);
            var batch = intake.refresh(selected, thread);
            if (batch == null || !batch.digest().equals(digest)) {
                return null;
            }
            var plan = scope.check(selected, thread, store);
            return store.handoff(batch, owner, clock.instant(), plan);
        }
    }

    private static int resume(String[] args,
            Map<String, String> env,
            PrintStream out,
            PrintStream err,
            Path dockerCli,
            Path file,
            QueueDatabase database,
            Clock clock,
            boolean unattended) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var id = UUID.fromString(args[4]);
        var queue = new TaskQueue(database);
        var initial = queue.status(id);
        var info = initial.quota();
        if (info == null) {
            return notReady(err);
        }
        // A cooldown is a not-before time, not evidence that the provider has capacity.
        // Unconfirmed invocations only inspect the queue, even after the cooldown has expired.
        var initialState = initial.task().state();
        boolean suspended = initialState == TaskQueue.State.WAITING_QUOTA;
        boolean active = initialState == TaskQueue.State.RUNNING || initialState == TaskQueue.State.CANCEL_REQUESTED;
        if ((!suspended && !active) || (!unattended && !"owner-confirmed".equals(env.get("PI_BRIDGE_QUOTA_RESUME")))) {
            return reportResume(out, initial.task());
        }
        if (info.path("automaticDispatch").booleanValue(false)) {
            err.println("pi-bridge: use the original github dispatch scope for automatic quota continuation");
            return reportResume(out, initial.task());
        }
        var snapshot = unattended ? GithubConfig.trusted(file) : null;
        if (snapshot != null) {
            if (!snapshot.config().quotaAvailability()) {
                return reportResume(out, initial.task());
            }
            // The pinned Codex OAuth transport has no reviewed, documented non-generation quota signal.
            if (!snapshot.config().quotaContinuationFallback()) {
                err.println("pi-bridge: no supported non-generation Codex quota check; no model request sent");
                return reportResume(out, initial.task());
            }
            if (!"owner-approved".equals(env.get("PI_BRIDGE_GITHUB_ACCEPT_RISK"))) {
                err.println("pi-bridge: quota continuation requires separate credential-risk acceptance (see GITHUB.md)");
                return 1;
            }
        }
        if (suspended && ((unattended && !QuotaState.unattendedRemaining(info.path("probeCount").intValue())) || Instant
                .parse(info.path("nextProbeAt").stringValue(Instant.EPOCH.toString()))
                .isAfter(clock.instant()))) {
            return reportResume(out, initial.task());
        }
        var config = snapshot == null ? GithubConfig.load(file) : snapshot.config();
        var api = GithubApi.configure(env, clock);
        String registryValue = env.get("PI_BRIDGE_QUOTA_REGISTRY");
        require(registryValue != null);
        var registry = QuotaRegistry.directory(Objects.requireNonNull(registryValue));
        var docker = DockerWorker.github(args[6], env, args.length == 9 ? args[7] : null, dockerCli);
        var git = new GithubGit(api, env.getOrDefault("PI_BRIDGE_GIT", "/usr/bin/git"));
        var dispatch = new GithubDispatch(api, git, docker, args[5], args[args.length - 1], err);
        LocalWorker.GithubGate gate = (q, owner) -> {
            var saved = q.transaction(false, connection -> QuotaState.read(connection, id));
            var state = q.status(id).task().state();
            if (saved == null || saved
                    .plan()
                    .automatic() || state != TaskQueue.State.WAITING_QUOTA || !QuotaState.due(saved, clock.instant(), unattended)) {
                return null;
            }
            var plan = saved.plan();
            if (!q.transaction(false, c -> QuotaState.available(c, plan.group(), clock.millis()))) {
                return null;
            }
            QuotaRegistry.bind(registry, plan.group(), queueRegistration(database, docker), false);
            var lock = q.lockGithub();
            try (lock) {
                var store = new GithubStore(q);
                var intake = new GithubIntake(config, api, store, clock);
                var selected = findIfPresent(intake, plan.repository());
                GithubDispatch.LocalScope unchanged = () -> {
                    var current = continuationConfig(file, snapshot);
                    var section = selected == null ? null : current.sections().get(selected.section());
                    if (selected == null || section == null || !plan
                            .fingerprint()
                            .equals(dispatch.fingerprint(policy(current, selected.section(), section, registry)))) {
                        throw new GithubDispatch.ScopeChanged("quota continuation configuration or Codex account changed");
                    }
                    QuotaRegistry.bind(registry, plan.group(), queueRegistration(database, docker), false);
                };
                boolean valid = false;
                try {
                    if (selected != null) {
                        dispatch.scope(selected, plan.thread(), store);
                        unchanged.verify();
                        valid = intake.revalidate(selected, plan.thread(), id, plan.digest());
                    }
                } catch (GithubDispatch.ScopeChanged | DockerWorker.Failure e) {
                    valid = false;
                } catch (GithubApi.ApiException e) {
                    if (e.statusCode() != 404) {
                        throw e;
                    }
                    valid = false;
                }
                if (!valid) {
                    q.transaction(true, c -> {
                        QuotaState.pause(c, id, "RESUME_AUTHORIZATION_OR_CONFIGURATION_CHANGED", clock.instant());
                        return null;
                    });
                    return null;
                }
                var repository = Objects.requireNonNull(selected);
                unchanged.verify();
                dispatch.continuation(task -> revalidate(q, intake, repository, plan.thread(), task, plan.digest()), unchanged, clock);
                return q.transaction(true, c -> QuotaState.claim(c, id, saved, owner, clock.instant(), unattended));
            }
        };
        var task = new LocalWorker(docker, err).runGithub(database, gate, dispatch::execute);
        var status = queue.status(id);
        if (task != null && task.state() == TaskQueue.State.SUCCEEDED) {
            out.println(status.result());
            return 0;
        }
        return reportResume(out, status.task());
    }

    private static GithubConfig continuationConfig(Path file, GithubConfig.@Nullable Snapshot expected) throws IOException {
        try {
            if (expected == null) {
                return GithubConfig.load(file);
            }
            var current = GithubConfig.trusted(file);
            if (expected.fingerprint().equals(current.fingerprint())) {
                return current.config();
            }
        } catch (IOException | IllegalArgumentException | SecurityException ignored) {
            // Treat unreadable or malformed policy as revoked, without logging configuration contents.
        }
        throw new GithubDispatch.ScopeChanged("quota continuation policy changed or is no longer readable");
    }

    private static int reportResume(PrintStream out, TaskQueue.Task task) {
        out.println(JSON.createObjectNode().put("task", task.id().toString()).put("state", task.state().name()));
        return task.state() == TaskQueue.State.WAITING_QUOTA ? 0 : 1;
    }

    static boolean revalidate(TaskQueue queue,
            GithubIntake intake,
            GithubIntake.Repository repository,
            int thread,
            UUID task,
            String digest) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var lock = queue.lockGithub();
        try (lock) {
            return intake.revalidate(repository, thread, task, digest);
        }
    }

    static String queueRegistration(QueueDatabase database, DockerWorker docker) {
        return GithubStore.hash(docker.scope() + "\n" + database.directory());
    }

    static String policy(GithubConfig config, GithubIntake.Repository selected, Path registry) {
        return policy(config, selected.section(), selected.policy(), registry);
    }

    private static String policy(GithubConfig config, String name, GithubConfig.Section section, Path registry) {
        return JSON
                .createArrayNode()
                .add(registry.toString())
                .add(name)
                .add(JSON.valueToTree(section.repositories().stream().sorted().toList()))
                .add(JSON.valueToTree(section.users().stream().sorted().toList()))
                .add(JSON.valueToTree(section.teams().stream().sorted().toList()))
                .add(JSON.valueToTree(config.excludedUsers().stream().sorted().toList()))
                .add(section.pollInterval().toString())
                .add(section.debounce().toString())
                .toString();
    }

    private static GithubIntake.Repository find(GithubIntake intake,
            String repository) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var selected = findIfPresent(intake, repository);
        require(selected != null);
        return Objects.requireNonNull(selected);
    }

    static GithubIntake.@Nullable Repository findIfPresent(GithubIntake intake,
            String repository) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        return intake.resolve().stream().filter(repo -> repo.configured().equals(repository)).findFirst().orElse(null);
    }

    private static void poll(GithubConfig config,
            QueueDatabase database,
            GithubApi api,
            Clock clock,
            PrintStream err,
            boolean once) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var intake = new GithubIntake(config, api, new GithubStore(new TaskQueue(database)), clock);
        var due = new HashMap<String, Instant>();
        config.sections().keySet().forEach(section -> due.put(section, Instant.MIN));
        while (!Thread.currentThread().isInterrupted()) {
            var next = due.values().stream().min(Instant::compareTo).orElseThrow();
            var now = clock.instant();
            if (next.isAfter(now)) {
                Thread.sleep(min(Duration.between(now, next), Duration.ofSeconds(30)));
                continue;
            }
            try {
                pollDue(config, database, clock, intake, due, now);
            } catch (IOException | SQLException | TaskQueue.Refusal e) {
                if (once) {
                    throw e;
                }
                report(e, err);
                var retry = retryAt(clock, e);
                due.replaceAll((section, at) -> at.isAfter(retry) ? at : retry);
            }
            if (once) {
                return;
            }
        }
        throw new InterruptedException();
    }

    private static void pollDue(GithubConfig config,
            QueueDatabase database,
            Clock clock,
            GithubIntake intake,
            Map<String, Instant> due,
            Instant now) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var catalogLock = database.lockGithub();
        List<GithubIntake.Repository> repositories;
        try (catalogLock) {
            repositories = intake.resolve();
        }
        @Nullable IOException failed = null;
        for (var entry : due.entrySet()) {
            if (entry.getValue().isAfter(now)) {
                continue;
            }
            var section = Objects.requireNonNull(config.sections().get(entry.getKey()));
            var retry = section.pollInterval();
            for (var repo : repositories) {
                if (!repo.section().equals(entry.getKey())) {
                    continue;
                }
                try {
                    pollRepository(database, intake, repo);
                } catch (IOException | SQLException | TaskQueue.Refusal e) {
                    if (e instanceof GithubApi.ApiException failure && failure.rateLimited()) {
                        throw failure;
                    }
                    failed = new IOException("GitHub repository scan failed", e);
                    retry = retry.compareTo(ERROR_DELAY) < 0 ? ERROR_DELAY : retry;
                }
            }
            entry.setValue(clock.instant().plus(retry));
        }
        if (failed != null) {
            throw failed;
        }
    }

    private static void pollRepository(QueueDatabase database,
            GithubIntake intake,
            GithubIntake.Repository repo) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        var lock = database.lockGithub();
        try (lock) {
            intake.poll(repo);
        }
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) < 0 ? a : b;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }

    private static int notReady(PrintStream err) {
        err.println("pi-bridge: no unchanged, approved and ready GitHub batch; poll and preview again");
        return 1;
    }

    static Instant retryAt(Clock clock, Exception e) {
        var retry = clock.instant().plus(ERROR_DELAY);
        if (e instanceof GithubApi.ApiException failure) {
            return failure.retryAt().filter(at -> at.isAfter(retry)).orElse(retry);
        }
        return retry;
    }

    static void report(Exception e, PrintStream err) {
        if (e instanceof GithubDispatch.ScopeChanged changed) {
            err.println("pi-bridge: " + changed.getMessage() + "; no dispatch");
        } else if (e instanceof TaskQueue.Refusal refusal) {
            err.println("pi-bridge: " + refusal.getMessage());
        } else if (e instanceof GithubApi.ApiException failure) {
            err.println("pi-bridge: GitHub request failed (HTTP " + failure.statusCode() + "); no dispatch on API uncertainty");
        } else {
            err.println("pi-bridge: GitHub operation failed; check the host login, repository scope and reviewed base");
        }
    }
}
