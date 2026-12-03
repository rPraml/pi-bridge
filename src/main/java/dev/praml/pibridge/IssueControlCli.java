package dev.praml.pibridge;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import org.jspecify.annotations.Nullable;

/**
 * Explicit foreground activation, on trusted local configuration only.
 */
final class IssueControlCli {
    private IssueControlCli() {
    }

    static int run(String[] args, Map<String, String> env, PrintStream err) {
        return run(args, env, err, Clock.systemUTC(), Math::random);
    }

    static int run(String[] args, Map<String, String> env, PrintStream err, Clock clock, DoubleSupplier jitter) {
        try {
            if (args.length < 3) {
                throw new IllegalArgumentException("Expected issues poll or issues recover; see --help");
            }
            boolean poll = "poll".equals(args[1]) && (args.length == 3 || (args.length == 4 && "--once".equals(args[3])));
            boolean recover = "recover".equals(args[1]) && args.length == 6 && "--confirm-stopped".equals(args[5]);
            if (!poll && !recover) {
                throw new IllegalArgumentException("Invalid issues command; see --help");
            }
            var config = IssueControlConfig.read(Path.of(args[2]));
            var api = GithubApi.configure(env, clock);
            try (var opened = new Opened(clock, jitter)) {
                for (var repo : config.repositories()) {
                    opened.add(api, repo, err);
                }
                if (recover) {
                    int issue = Integer.parseInt(args[4]);
                    if (issue <= 0) {
                        throw new IllegalArgumentException("Expected a positive issue number");
                    }
                    var repo = opened.repositories
                            .stream()
                            .filter(r -> r.slug().equalsIgnoreCase(args[3]))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("Repository is not configured"));
                    var pending = opened.unsettled();
                    if (pending != null && (!pending.repository().slug().equals(repo.slug()) || pending.issue() != issue)) {
                        throw new IOException("Resolve the other unsettled task before explicit recovery");
                    }
                    repo.control().recover(issue, true);
                    return 0;
                }
                boolean once = args.length == 4;
                do {
                    try {
                        opened.poll();
                    } catch (IOException | RpcFailure e) {
                        err.println("pi-bridge: issue poll deferred: " + e.getMessage());
                        PiExecution.reportCleanup(e, err);
                        if (once) {
                            return 1;
                        }
                    }
                    if (!once) {
                        Thread.sleep(config.interval());
                    }
                } while (!once && !Thread.currentThread().isInterrupted());
                return 0;
            }
        } catch (IllegalArgumentException e) {
            err.println("pi-bridge: " + e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        } catch (IOException | RpcFailure e) {
            err.println("pi-bridge: " + e.getMessage());
            PiExecution.reportCleanup(e, err);
            return 1;
        } catch (SQLException e) {
            err.println("pi-bridge: issue control state or installation binding could not be verified");
            return 1;
        }
    }

    private record Managed(String slug, TaskCoordinator coordinator, GithubIssueControl control) {
    }

    private record Unsettled(Managed repository, int issue) {
    }

    private static final class Opened implements AutoCloseable {
        private final List<Managed> repositories = new ArrayList<>();
        private final Clock clock;
        private final DoubleSupplier jitter;

        Opened(Clock clock, DoubleSupplier jitter) {
            this.clock = clock;
            this.jitter = jitter;
        }

        private boolean cooling(String account) throws SQLException {
            long now = clock.millis();
            for (var repo : repositories) {
                if (repo.coordinator().store().quotaUntil(account) > now) {
                    return true;
                }
            }
            return false;
        }

        void add(GithubApi api, IssueControlConfig.Repository repo, PrintStream err) throws IOException, SQLException {
            TaskCoordinator.PullRequests remote = (cfg, branch) -> TaskCoordinator.findPullRequest(api, cfg, branch);
            var coordinator = TaskCoordinator.open(repo.root(), repo.coordinator(), remote, clock, jitter);
            var control = new GithubIssueControl(api, repo, coordinator, err, this::cooling);
            repositories.add(new Managed(repo.coordinator().repository(), coordinator, control));
        }

        @Nullable Unsettled unsettled() throws IOException, SQLException {
            @Nullable Unsettled recovery = null;
            for (var repo : repositories) {
                for (int issue : repo.coordinator().store().unsettledIssues()) {
                    if (recovery != null) {
                        throw new IOException("Multiple unsettled installations; inspect them before continuing");
                    }
                    recovery = new Unsettled(repo, issue);
                }
            }
            return recovery;
        }

        void poll() throws IOException, SQLException, InterruptedException, RpcFailure {
            var recovery = unsettled();
            if (recovery != null) {
                recovery.repository().control().recover(recovery.issue(), false);
                return;
            }
            for (var repo : repositories) {
                repo.control().poll();
            }
        }

        @Override
        public void close() throws IOException {
            IOException failed = null;
            for (var repo : repositories) {
                try {
                    repo.coordinator().close();
                } catch (IOException | SQLException e) {
                    if (failed == null) {
                        failed = new IOException("Failed to close issue coordinator state", e);
                    } else {
                        failed.addSuppressed(e);
                    }
                }
            }
            if (failed != null) {
                throw failed;
            }
        }
    }
}
