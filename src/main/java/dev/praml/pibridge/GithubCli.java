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
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;

import static dev.praml.pibridge.PiRpc.JSON;

final class GithubCli {
    private static final Duration ERROR_DELAY = Duration.ofSeconds(30);

    private GithubCli() {
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            require(args.length >= 4);
            String command = args[1];
            switch (command) {
                case "poll" -> require(args.length == 4 || (args.length == 5 && "--once".equals(args[4])));
                case "preview" -> require(args.length == 6);
                case "run" -> require((args.length == 8 || args.length == 9) && args[6].matches("[0-9a-f]{64}"));
                default -> throw new IllegalArgumentException();
            }
            var config = GithubConfig.load(Path.of(args[2]));
            var database = new QueueDatabase(Path.of(args[3]));
            var clock = Clock.systemUTC();
            try (var api = new GithubApi(config.appId(), config.privateKey(), clock)) {
                if ("poll".equals(command)) {
                    poll(config, database, api, clock, err, args.length == 5);
                    return 0;
                }
                int thread = Integer.parseInt(args[5]);
                require(thread > 0);
                String repository = args[4].toLowerCase(Locale.ROOT);
                if ("preview".equals(command)) {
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
                }
                var execution = PiExecution.configure(args[7], env, args.length == 9 ? args[8] : "30");
                var task = new LocalWorker(execution, 1, err).runGithub(database, (queue, owner) -> {
                    var lock = database.lockGithub();
                    try (lock) {
                        return claim(config, api, clock, repository, thread, args[6], queue, owner);
                    }
                });
                if (task == null) {
                    return notReady(err);
                }
                out.println(JSON.writeValueAsString(task));
                return task.state() == TaskQueue.State.SUCCEEDED ? 0 : 1;
            }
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

    static TaskQueue.@Nullable Claim claim(GithubConfig config,
            GithubApi api,
            Clock clock,
            String repository,
            int thread,
            String digest,
            TaskQueue queue,
            String owner) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var store = new GithubStore(queue);
        var intake = new GithubIntake(config, api, store, clock);
        var selected = find(intake, repository);
        var batch = intake.refresh(selected, thread);
        return batch == null || !batch.digest().equals(digest) ? null : store.handoff(batch, owner, clock.instant());
    }

    private static GithubIntake.Repository find(GithubIntake intake,
            String repository) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        return intake
                .resolve()
                .stream()
                .filter(repo -> repo.configured().equals(repository))
                .findFirst()
                .orElseThrow(IllegalArgumentException::new);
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
                var retry = clock.instant().plus(ERROR_DELAY);
                if (e instanceof GithubApi.ApiException failure) {
                    var suggested = failure.retryAt();
                    if (suggested.isPresent() && suggested.get().isAfter(retry)) {
                        retry = suggested.get();
                    }
                }
                var resume = retry;
                due.replaceAll((section, at) -> at.isAfter(resume) ? at : resume);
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

    private static void report(Exception e, PrintStream err) {
        if (e instanceof GithubApi.ApiException failure) {
            err.println("pi-bridge: GitHub request failed (HTTP " + failure.statusCode() + "); no dispatch on API uncertainty");
        } else {
            err.println("pi-bridge: GitHub intake, queue, or supervised run failed");
        }
    }
}
