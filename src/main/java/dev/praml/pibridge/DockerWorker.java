package dev.praml.pibridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import static dev.praml.pibridge.RpcFailure.Kind.CANCELLED;
import static dev.praml.pibridge.RpcFailure.Kind.CLEANUP;

/**
 * Local Docker control plane. Only the attach process talks RPC; its output never controls Docker.
 */
final class DockerWorker {
    static final Duration STOP_GRACE = Duration.ofSeconds(16);
    private static final Duration CONTROL_TIMEOUT = Duration.ofSeconds(4);
    private static final int CONTROL_LIMIT = 64 * 1024;
    private static final String LABEL = "dev.praml.pi-bridge.queue";
    private static final Pattern IMAGE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_./:@-]{0,255}");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern USER = Pattern.compile("[1-9][0-9]{0,9}:[1-9][0-9]{0,9}");
    private static final Pattern MODEL = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_./:@+-]{0,255}");

    private final Path executable;
    private final Path socket;
    private final String image;
    private final Duration timeout;
    private final Path auth;
    private final @Nullable Path key;
    private final @Nullable Path knownHosts;
    private final @Nullable String model;
    private final String network;
    private long nextSweep;
    private String scope = "";
    private String imageId = "";
    private String user = "";

    private DockerWorker(Path executable,
            Path socket,
            String image,
            Duration timeout,
            Path auth,
            @Nullable Path key,
            @Nullable Path knownHosts,
            @Nullable String model,
            String network) {
        this.executable = executable;
        this.socket = socket;
        this.image = image;
        this.timeout = timeout;
        this.auth = auth;
        this.key = key;
        this.knownHosts = knownHosts;
        this.model = model;
        this.network = network;
    }

    static DockerWorker configure(String image, Map<String, String> env, String seconds) throws IOException {
        return configure(image, env, seconds, Path.of("/usr/bin/docker"));
    }

    static DockerWorker configure(String image, Map<String, String> env, String seconds, Path executable) throws IOException {
        Path socket = absolute(env.getOrDefault("PI_BRIDGE_DOCKER_SOCKET", "/run/docker.sock")).toRealPath();
        if ((mode(socket) & 0170000) != 0140000) {
            throw new IllegalArgumentException();
        }
        Path auth = absolute(env.get("PI_BRIDGE_DOCKER_AUTH_FILE"));
        String sshKey = env.get("PI_BRIDGE_DOCKER_SSH_KEY");
        String hosts = env.get("PI_BRIDGE_DOCKER_KNOWN_HOSTS");
        String model = env.get("PI_BRIDGE_DOCKER_MODEL");
        String network = env.getOrDefault("PI_BRIDGE_DOCKER_NETWORK", "bridge");
        if (!IMAGE.matcher(image).matches() || !"auth.json".equals(auth
                .getFileName()
                .toString()) || (sshKey == null) != (hosts == null) || (model != null && !MODEL
                .matcher(model)
                .matches()) || !("bridge".equals(network) || "none".equals(network))) {
            throw new IllegalArgumentException();
        }
        Path keyPath = sshKey == null ? null : absolute(sshKey);
        Path hostsPath = hosts == null ? null : absolute(hosts);
        return new DockerWorker(executable, socket, image, PiExecution.timeout(seconds), auth, keyPath, hostsPath, model, network);
    }

    void prepare(TaskQueue queue) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        String format = "{{.ID}} {{.MemoryLimit}} {{.SwapLimit}} {{.CPUCfsQuota}} {{.PidsLimit}} {{json .SecurityOptions}}";
        String[] engine = control("info", "--format", format).split(" ", 6);
        if (engine.length != 6 || !engine[0].matches("[a-zA-Z0-9_:-]{1,128}")) {
            throw new IOException();
        }
        scope = Objects.requireNonNull(queue.dockerScope(new TaskQueue.DockerEndpoint(engine[0], socket.toString()))).toString();
        sweep();
        // Clean up even if a subsequent launch prerequisite changed since the crash.
        if (!List
                .of(engine)
                .subList(1, 5)
                .stream()
                .allMatch("true"::equals) || engine[5].contains("name=rootless") || engine[5].contains("name=userns")) {
            throw new IOException();
        }
        String imageFormat = "{{.Id}} {{.Config.User}} {{json .Config.Volumes}}";
        String[] metadata = control("image", "inspect", "--format", imageFormat, "--", image).split(" ", -1);
        if (metadata.length != 3 || !metadata[0].startsWith("sha256:") || !ID.matcher(metadata[0].substring(7)).matches() || !USER
                .matcher(metadata[1])
                .matches() || !("null".equals(metadata[2]) || "{}".equals(metadata[2]))) {
            throw new IOException();
        }
        imageId = metadata[0];
        user = metadata[1];
        verifyCredentials();
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    void sweepIfDue() throws IOException {
        if (System.nanoTime() - nextSweep >= 0) {
            sweep();
        }
    }

    private void sweep() throws IOException {
        remove(null);
        // A create submitted before a crash can appear after the first sweep. It cannot start by itself.
        nextSweep = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    }

    JsonNode run(TaskQueue.Claim claim) throws IOException, RpcFailure {
        verifyCredentials();
        if (Thread.currentThread().isInterrupted()) {
            throw new RpcFailure(CANCELLED);
        }
        String name = "pibridge-" + scope + "-" + claim.id();
        try (var container = new Container(name)) {
            return PiExecution.exchange(command("start", "--attach", "--interactive", container.id), timeout, claim.prompt());
        }
    }

    private final class Container implements AutoCloseable {
        private final String id;

        Container(String name) throws RpcFailure {
            try {
                id = control(createArgs(name).toArray(String[]::new));
                if (!ID.matcher(id).matches()) {
                    throw new IOException();
                }
            } catch (IOException e) {
                try {
                    remove(name);
                } catch (IOException ignored) {
                    // Recovery retries the removal. Never begin another attempt on an ambiguous create.
                }
                throw new RpcFailure(CLEANUP);
            }
        }

        @Override
        public void close() throws RpcFailure {
            try {
                // Using the ID fences a concurrent start and prevents accidental removal by reused name.
                control("rm", "--force", "--volumes", "--", id);
            } catch (IOException e) {
                throw new RpcFailure(CLEANUP);
            }
        }
    }

    private List<String> createArgs(String name) {
        var args = new ArrayList<>(List.of("create", "--name", name, "--label", LABEL + "=" + scope, "--interactive", "--init"));
        args.addAll(List.of("--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges"));
        args.addAll(List.of("--no-healthcheck", "--restart=no", "--pull=never"));
        args.addAll(List.of("--log-driver=none", "--user", user, "--workdir", "/workspace", "--network", network));
        args.addAll(List.of("--cpus=2", "--memory=2g", "--memory-swap=2g", "--pids-limit=128"));
        args.addAll(List.of("--shm-size=32m", "--ulimit", "nofile=1024:1024"));
        args.addAll(List.of("--tmpfs", tmpfs("/workspace", "512m", true), "--tmpfs", tmpfs("/home/worker", "64m", true)));
        args.addAll(List.of("--tmpfs", tmpfs("/tmp", "128m", true), "--tmpfs", tmpfs("/pi-agent", "16m", false)));
        args.addAll(List.of("--mount", "type=volume,source=pibridge-cache-" + scope + ",target=/cache"));
        args.addAll(List.of("--mount", bind(auth, "/pi-agent/auth.json", false)));
        if (key != null && knownHosts != null) {
            args.addAll(List.of("--mount", bind(key, "/credentials/git_key", true)));
            args.addAll(List.of("--mount", bind(knownHosts, "/credentials/known_hosts", true)));
        }
        args.addAll(List.of("--entrypoint", "/usr/local/bin/pi-bridge-worker", imageId, "--mode", "rpc"));
        args.addAll(List.of("--no-session", "--no-extensions", "--no-mcp", "--no-approve", "--offline"));
        args.addAll(List.of("--no-skills", "--no-prompt-templates", "--no-themes", "--no-context-files"));
        args.addAll(List.of("--tools", "read,bash,edit,write"));
        if (model != null) {
            args.addAll(List.of("--model", model));
        }
        return args;
    }

    private String tmpfs(String target, String size, boolean exec) {
        String[] ids = user.split(":", 2);
        return target + ":rw,nosuid,nodev," + (exec ? "exec" : "noexec") + ",size=" + size + ",mode=0700,uid=" + ids[0] + ",gid=" + ids[1];
    }

    private static String bind(Path source, String target, boolean readOnly) {
        return "type=bind,source=" + source + ",target=" + target + (readOnly ? ",readonly" : "");
    }

    private void remove(@Nullable String name) throws IOException {
        var filters = new ArrayList<>(List.of("ps", "--all", "--quiet", "--no-trunc", "--filter", "label=" + LABEL + "=" + scope));
        if (name != null) {
            filters.addAll(List.of("--filter", "name=^/" + name + "$"));
        }
        String listing = control(filters.toArray(String[]::new));
        if (!listing.isEmpty()) {
            var ids = listing.lines().toList();
            if (!ids.stream().allMatch(id -> ID.matcher(id).matches())) {
                throw new IOException();
            }
            var args = new ArrayList<>(List.of("rm", "--force", "--volumes", "--"));
            args.addAll(ids);
            control(args.toArray(String[]::new));
        }
    }

    private void verifyCredentials() throws IOException {
        verifyFile(auth, 0600, 07177);
        if (!Files.isWritable(auth)) {
            throw new IOException();
        }
        if (key != null && knownHosts != null) {
            verifyFile(key, 0400, 07177);
            verifyFile(knownHosts, 0400, 0033);
        }
    }

    private void verifyFile(Path file, int required, int forbidden) throws IOException {
        if (!file.equals(file.toRealPath()) || !Files.isRegularFile(file) || !Files.isReadable(file) || !Integer
                .valueOf(1)
                .equals(Files.getAttribute(file, "unix:nlink")) || !user.startsWith(Files.getAttribute(file, "unix:uid") + ":")) {
            throw new IOException();
        }
        int mode = mode(file);
        if ((mode & required) != required || (mode & forbidden) != 0) {
            throw new IOException();
        }
    }

    private static Path absolute(@Nullable String value) {
        if (value == null || value.chars().anyMatch(ch -> ch == ',' || ch == '"' || Character.isISOControl(ch))) {
            throw new IllegalArgumentException();
        }
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.equals(path.normalize()) || path.getParent() == null) {
            throw new IllegalArgumentException();
        }
        return path;
    }

    private static int mode(Path file) throws IOException {
        return (Integer) Files.getAttribute(file, "unix:mode");
    }

    private ProcessBuilder command(String... args) {
        // /dev/null cannot hold a Docker CLI config (including proxy or credential helpers).
        var command = new ArrayList<>(List.of(executable.toString(), "--config", "/dev/null", "--host", "unix://" + socket));
        command.addAll(Arrays.asList(args));
        var builder = new ProcessBuilder(command);
        builder.environment().clear();
        return builder;
    }

    private static long remaining(long until) {
        return Math.max(0, until - System.nanoTime());
    }

    private String control(String... args) throws IOException {
        Process process = command(args)
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        var output = new FutureTask<>(() -> process.getInputStream().readNBytes(CONTROL_LIMIT + 1));
        Thread reader = Thread.ofVirtual().name("docker-control").start(output);
        long until = System.nanoTime() + CONTROL_TIMEOUT.toNanos();
        // Cleanup (and an in-flight create) must finish even after the attempt is interrupted.
        boolean interrupted = Thread.interrupted();
        try {
            while (System.nanoTime() < until) {
                try {
                    if (!process.waitFor(remaining(until), TimeUnit.NANOSECONDS) || !reader.join(Duration.ofNanos(remaining(until)))) {
                        break;
                    }
                    byte[] bytes = output.resultNow();
                    if (process.exitValue() != 0 || bytes.length > CONTROL_LIMIT) {
                        throw new IOException();
                    }
                    return new String(bytes, StandardCharsets.UTF_8).strip();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (IllegalStateException e) {
                    throw new IOException();
                }
            }
            throw new IOException();
        } finally {
            process.destroyForcibly();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
