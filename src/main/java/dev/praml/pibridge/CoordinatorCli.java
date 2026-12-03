package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;

/**
 * A local, explicit foreground tick, not an issue dispatcher or daemon.
 */
final class CoordinatorCli {
    private CoordinatorCli() {
    }

    static int run(String[] args, Map<String, String> env, InputStream input, PrintStream out, PrintStream err) {
        if ((args.length != 13 && args.length != 14) || !"run".equals(args[1])) {
            err.println("pi-bridge: use --help for the coordinator run arguments");
            return 2;
        }
        boolean submit = args.length == 14 && "--submit".equals(args[13]);
        boolean confirm = args.length == 14 && "--confirm-stopped".equals(args[13]);
        try {
            if (args.length == 14 && !submit && !confirm) {
                throw new IllegalArgumentException("Unknown coordinator option");
            }
            int issue = Integer.parseInt(args[12]);
            if (issue <= 0) {
                throw new IllegalArgumentException("Expected a positive issue number");
            }
            var profile = new NativePiRunner.Profile(args[9], args[10], args[11]);
            var clone = absolute(args[3]);
            var pi = absolute(args[7]);
            var agent = absolute(args[8]);
            var config = new TaskCoordinator.Config(clone, args[4], Long.parseLong(args[5]), args[6], pi, agent, profile);
            var api = GithubApi.configure(env, Clock.systemUTC());
            var prompt = submit ? PiBridge.readPrompt(input) : null;
            TaskCoordinator.PullRequests remote = (repo, branch) -> TaskCoordinator.findPullRequest(api, repo, branch);
            try (var coordinator = TaskCoordinator.open(absolute(args[2]), config, remote)) {
                var result = coordinator.run(issue, prompt, confirm);
                var status = PiRpc.JSON.createObjectNode().put("id", result.id().toString()).put("state", result.state().name());
                if (result.prNumber() != null) {
                    status.put("pullRequest", result.prNumber().longValue());
                }
                out.println(PiRpc.JSON.writeValueAsString(status));
                return switch (result.state()) {
                    case FAILED, RECOVERY_REQUIRED -> 1;
                    default -> 0;
                };
            }
        } catch (IllegalArgumentException e) {
            err.println("pi-bridge: invalid coordinator options or local assignment; see --help");
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 130;
        } catch (RpcFailure e) {
            err.println("pi-bridge: " + e.getMessage());
            PiExecution.reportCleanup(e, err);
            return e.kind == RpcFailure.Kind.CANCELLED ? 130 : 1;
        } catch (SQLException e) {
            err.println("pi-bridge: task or installation state could not be verified or updated");
            return 1;
        } catch (IOException e) {
            err.println("pi-bridge: " + e.getMessage());
            return 1;
        }
    }

    private static Path absolute(String raw) {
        Path path = Path.of(raw);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("Expected an absolute local path");
        }
        return path;
    }
}
