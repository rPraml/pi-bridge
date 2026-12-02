package dev.praml.pibridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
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

    // Only bridge-owned messages from these exceptions may be printed by the CLI.
    static final class InvalidOptions extends IllegalArgumentException {
        @Serial
        private static final long serialVersionUID = 1L;

        InvalidOptions(String message) {
            super(message);
        }
    }

    static final class Failure extends IOException {
        @Serial
        private static final long serialVersionUID = 1L;

        Failure(String message) {
            super(message);
        }
    }

    private final Path executable;
    private final Path socket;
    private final String image;
    private final Duration timeout;
    private final @Nullable CodingBudget budget;
    private final Path auth;
    private final @Nullable Path key;
    private final @Nullable Path knownHosts;
    private final @Nullable String model;
    private final String network;
    private final boolean github;
    private long nextSweep;
    private String scope = "";
    private String imageId = "";
    private String user = "";
    private @Nullable String resumeAccount;

    private DockerWorker(Path executable,
            Path socket,
            String image,
            Duration timeout,
            Path auth,
            @Nullable Path key,
            @Nullable Path knownHosts,
            @Nullable String model,
            String network,
            boolean github,
            @Nullable CodingBudget budget) {
        this.executable = executable;
        this.socket = socket;
        this.image = image;
        this.timeout = timeout;
        this.budget = budget;
        this.auth = auth;
        this.key = key;
        this.knownHosts = knownHosts;
        this.model = model;
        this.network = network;
        this.github = github;
    }

    static DockerWorker configure(String image, Map<String, String> env, String seconds) {
        return configure(image, env, seconds, Path.of("/usr/bin/docker"));
    }

    static DockerWorker configure(String image, Map<String, String> env, String seconds, Path executable) {
        return configure(image, env, seconds, executable, false);
    }

    static DockerWorker github(String image, Map<String, String> env, @Nullable String seconds, Path executable) {
        return configure(image, env, seconds, executable, true);
    }

    static DockerWorker githubAutomatic(GithubConfig.Dispatch profile, Map<String, String> env, Path executable) {
        var workerEnv = new java.util.HashMap<>(env);
        workerEnv.put("PI_BRIDGE_DOCKER_MODEL", profile.model());
        var docker = github(profile.image(), workerEnv, profile.seconds(), executable);
        var limits = docker.codingBudget();
        if (limits.active().compareTo(docker.timeout) > 0 || limits.verification().compareTo(docker.timeout) > 0) {
            throw new InvalidOptions("automatic dispatch budget deadlines may not exceed local timeout-seconds");
        }
        return docker;
    }

    private static DockerWorker configure(String image,
            Map<String, String> env,
            @Nullable String seconds,
            Path executable,
            boolean github) {
        Path socket = resolveSocket(absolute("PI_BRIDGE_DOCKER_SOCKET", env.getOrDefault("PI_BRIDGE_DOCKER_SOCKET", "/run/docker.sock")));
        String authOption = github ? "PI_BRIDGE_GITHUB_AUTH_FILE" : "PI_BRIDGE_DOCKER_AUTH_FILE";
        Path auth = absolute(authOption, env.get(authOption));
        String sshKey = env.get("PI_BRIDGE_DOCKER_SSH_KEY");
        String hosts = env.get("PI_BRIDGE_DOCKER_KNOWN_HOSTS");
        String model = env.get("PI_BRIDGE_DOCKER_MODEL");
        String network = env.getOrDefault("PI_BRIDGE_DOCKER_NETWORK", "bridge");
        if (!IMAGE.matcher(image).matches()) {
            throw new InvalidOptions("Docker worker requires a valid local image reference");
        }
        if (!"auth.json".equals(auth.getFileName().toString())) {
            throw new InvalidOptions(authOption + " must point to a file named auth.json");
        }
        if (github && (sshKey != null || hosts != null)) {
            throw new InvalidOptions("GitHub dispatch does not accept SSH credential mounts");
        }
        if ((sshKey == null) != (hosts == null)) {
            throw new InvalidOptions("set PI_BRIDGE_DOCKER_SSH_KEY and PI_BRIDGE_DOCKER_KNOWN_HOSTS together, or omit both");
        }
        if (model != null && !MODEL.matcher(model).matches()) {
            throw new InvalidOptions("PI_BRIDGE_DOCKER_MODEL must be a valid Pi model selector");
        }
        if (!("bridge".equals(network) || "none".equals(network))) {
            throw new InvalidOptions("PI_BRIDGE_DOCKER_NETWORK must be bridge or none");
        }
        Path keyPath = sshKey == null ? null : absolute("PI_BRIDGE_DOCKER_SSH_KEY", sshKey);
        Path hostsPath = hosts == null ? null : absolute("PI_BRIDGE_DOCKER_KNOWN_HOSTS", hosts);
        Duration timeout = github ? githubTimeout(seconds) : localTimeout(Objects.requireNonNull(seconds));
        var budget = github ? CodingBudget.configure(env, timeout) : null;
        return new DockerWorker(executable, socket, image, timeout, auth, keyPath, hostsPath, model, network, github, budget);
    }

    private static Duration localTimeout(String seconds) {
        try {
            return PiExecution.timeout(seconds);
        } catch (IllegalArgumentException e) {
            throw new InvalidOptions("Docker worker task timeout must be an integer from 1 to 300 seconds");
        }
    }

    static Duration githubTimeout(@Nullable String seconds) {
        try {
            int value = seconds == null ? 3600 : Integer.parseInt(seconds);
            if (value >= 1 && value <= 7200) {
                return Duration.ofSeconds(value);
            }
        } catch (NumberFormatException ignored) {
            // Report only a bridge-owned diagnostic.
        }
        throw new InvalidOptions("GitHub timeout must be an integer from 1 to 7200 seconds");
    }

    private static Path resolveSocket(Path configured) {
        try {
            Path socket = configured.toRealPath();
            if (((Integer) Files.getAttribute(socket, "unix:mode") & 0170000) != 0140000) {
                throw new InvalidOptions("PI_BRIDGE_DOCKER_SOCKET must point to a local Unix socket");
            }
            return socket;
        } catch (IOException | SecurityException | UnsupportedOperationException e) {
            throw new InvalidOptions("cannot resolve PI_BRIDGE_DOCKER_SOCKET; check that the local socket exists and is accessible");
        }
    }

    void prepare(TaskQueue queue) throws IOException, InterruptedException, SQLException, TaskQueue.Refusal {
        String format = "{{.ID}} {{.MemoryLimit}} {{.SwapLimit}} {{.CPUCfsQuota}} {{.PidsLimit}} {{json .SecurityOptions}}";
        String[] engine = control("info", "--format", format).split(" ", 6);
        if (engine.length != 6 || !engine[0].matches("[a-zA-Z0-9_:-]{1,128}")) {
            throw new Failure("Docker info returned invalid engine metadata; check Docker CLI and daemon compatibility");
        }
        scope = Objects.requireNonNull(queue.dockerScope(new TaskQueue.DockerEndpoint(engine[0], socket.toString()))).toString();
        sweep();
        // Recovery is safe after the sweep, even if a launch prerequisite changed since the crash.
        queue.recover();
        var limits = List.of("memory", "swap", "CPU quota", "PID");
        for (int i = 0; i < limits.size(); i++) {
            if (!"true".equals(engine[i + 1])) {
                throw new Failure("Docker info did not confirm " + limits.get(i) + " limits; select a daemon with this cgroup limit");
            }
        }
        if (engine[5].contains("name=rootless") || engine[5].contains("name=userns")) {
            throw new Failure("Docker worker requires a daemon without rootless mode or user namespace remapping for private bind mounts");
        }
        // Newer engines can omit unset config keys. Unlike field access, index returns nil for an absent map key.
        String imageFormat = "{{.Id}} {{with index .Config \"User\"}}{{.}}{{end}} {{json (index .Config \"Volumes\")}}";
        String[] metadata = control("image", "inspect", "--format", imageFormat, "--", image).split(" ", 3);
        if (metadata.length != 3 || !metadata[0].startsWith("sha256:") || !ID.matcher(metadata[0].substring(7)).matches()) {
            throw new Failure("Docker image inspect returned invalid image metadata; check Docker CLI and daemon compatibility");
        }
        if (!USER.matcher(metadata[1]).matches()) {
            throw new Failure("Docker worker image must specify a numeric non-root USER as UID:GID");
        }
        if (!("null".equals(metadata[2]) || "{}".equals(metadata[2]))) {
            throw new Failure("Docker worker image must not declare VOLUME mounts; rebuild without them");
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

    CodingBudget codingBudget() {
        return Objects.requireNonNull(budget);
    }

    record Resume(QuotaCheckpoint.Attempt attempt, PiExecution.Session session, @Nullable String priorBudget, boolean automatic) {
    }

    record Checkout(Path source, String commit, @Nullable Path patch, @Nullable Path ledger, @Nullable List<String> test,
                    @Nullable Resume resume) {
        Checkout(Path source, String commit, @Nullable Path patch, @Nullable Path ledger, @Nullable List<String> test) {
            this(source, commit, patch, ledger, test, null);
        }
    }

    String resumableModel() {
        if (model == null || !model.matches("openai-codex/[A-Za-z0-9._-]{1,120}")) {
            throw new InvalidOptions("quota resumption requires an explicit openai-codex model ID");
        }
        return model.substring("openai-codex/".length());
    }

    String automaticFingerprint() throws IOException {
        verifyCredentials();
        var credential = Files.readAttributes(auth, "unix:ino,dev,ctime", java.nio.file.LinkOption.NOFOLLOW_LINKS);
        var endpoint = Files.readAttributes(socket, "unix:ino,dev", java.nio.file.LinkOption.NOFOLLOW_LINKS);
        return GithubStore.hash(PiRpc.JSON
                .createArrayNode()
                .add(scope)
                .add(imageId)
                .add(user)
                .add(network)
                .add(model)
                .add(auth.toString())
                .add(Objects.requireNonNull(credential.get("ino")).toString())
                .add(Objects.requireNonNull(credential.get("dev")).toString())
                .add(Objects.requireNonNull(credential.get("ctime")).toString())
                .add(socket.toString())
                .add(Objects.requireNonNull(endpoint.get("ino")).toString())
                .add(Objects.requireNonNull(endpoint.get("dev")).toString())
                .add(codingBudget().limits().toString())
                .add(codingBudget().verification().toString())
                .toString());
    }

    String resumeFingerprint() throws Failure {
        verifyCredentials();
        String guards = codingBudget().limits() + "\n" + codingBudget().verification();
        String account = codexAccount();
        resumeAccount = account;
        return GithubStore.hash(String.join("\n", imageId, resumableModel(), network, guards, account));
    }

    private String codexAccount() throws Failure {
        // Match the account claim used by Pi 1.7.0's Codex transport. This is a local
        // configuration binding, not JWT authentication; only the provider validates the credential.
        try (var in = Files.newInputStream(auth, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            var bytes = in.readNBytes(CONTROL_LIMIT + 1);
            if (bytes.length <= CONTROL_LIMIT) {
                var credential = PiRpc.JSON.readTree(bytes).path("openai-codex");
                var parts = credential.path("access").stringValue("").split("\\.", -1);
                if ("oauth".equals(credential.path("type").stringValue(null)) && parts.length == 3) {
                    var claims = PiRpc.JSON.readTree(Base64.getDecoder().decode(parts[1]));
                    String account = claims.path("https://api.openai.com/auth").path("chatgpt_account_id").stringValue("");
                    if (account.matches("[A-Za-z0-9_-]{1,128}")) {
                        return account;
                    }
                }
            }
        } catch (IOException | JacksonException | IllegalArgumentException | SecurityException ignored) {
            // Do not echo file contents, paths or parse errors.
        }
        throw new Failure("quota resumption requires a readable Codex OAuth account binding");
    }

    String scope() {
        return scope;
    }

    JsonNode run(TaskQueue.Claim claim) throws IOException, RpcFailure {
        return run(claim, claim.prompt(), null);
    }

    JsonNode run(TaskQueue.Claim claim, String prompt, @Nullable Checkout checkout) throws IOException, RpcFailure {
        verifyCredentials();
        if (checkout != null && checkout.resume() != null && !codexAccount().equals(resumeAccount)) {
            throw new Failure("Codex account changed after quota authorization");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new RpcFailure(CANCELLED);
        }
        String name = "pibridge-" + scope + "-" + claim.id();
        try (var container = new Container(name, checkout)) {
            // The in-container active watchdog stops new sends and gets a short
            // chance to exit/export before the hard attach deadline.
            Duration deadline = checkout == null ? timeout : codingBudget().active().plusSeconds(5);
            var resume = checkout == null ? null : checkout.resume();
            var session = resume == null ? null : resume.session();
            var attach = command("start", "--attach", "--interactive", container.id);
            return PiExecution.exchange(attach, deadline, prompt, checkout != null, session);
        }
    }

    TaskQueue.@Nullable Outcome test(TaskQueue.Claim claim, Checkout checkout) throws IOException, RpcFailure, InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        String name = "pibridge-" + scope + "-" + claim.id() + "-test";
        try (var container = new Container(name, checkout)) {
            long deadline = System.nanoTime() + codingBudget().verification().toNanos();
            var process = command("start", "--attach", container.id)
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                    .redirectErrorStream(true)
                    .start();
            var tail = new VerifierOutput();
            var drain = new FutureTask<>(() -> {
                try (var stream = process.getInputStream()) {
                    tail.read(stream);
                }
                return null;
            });
            var reader = Thread.ofVirtual().name("docker-verifier-output").start(drain);
            try {
                if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS) || !reader.join(Duration.ofNanos(remaining(deadline)))) {
                    return TaskQueue.Outcome.verificationFailure("GITHUB_TEST_TIMEOUT", tail.snapshot());
                }
                if (drain.state() != java.util.concurrent.Future.State.SUCCESS) {
                    return TaskQueue.Outcome.verificationFailure("GITHUB_TEST_OUTPUT", tail.snapshot());
                }
                return process.exitValue() == 0 ? null : TaskQueue.Outcome.verificationFailure("GITHUB_TEST", tail.snapshot());
            } finally {
                process.destroyForcibly();
                reader.interrupt();
            }
        }
    }

    // One writer, with a concurrent snapshot only when the attach deadline is exceeded.
    private static final class VerifierOutput {
        private final byte[] ring = new byte[TaskQueue.VERIFICATION_OUTPUT_LIMIT];
        private int cursor;
        private int size;

        void read(InputStream stream) throws IOException {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                append(buffer, count);
            }
        }

        private synchronized void append(byte[] buffer, int count) {
            int first = Math.min(count, ring.length - cursor);
            System.arraycopy(buffer, 0, ring, cursor, first);
            System.arraycopy(buffer, first, ring, 0, count - first);
            cursor = (cursor + count) % ring.length;
            size = Math.min(size + count, ring.length);
        }

        synchronized byte[] snapshot() {
            if (size < ring.length) {
                return Arrays.copyOf(ring, size);
            }
            byte[] result = new byte[size];
            int first = size - cursor;
            System.arraycopy(ring, cursor, result, 0, first);
            System.arraycopy(ring, 0, result, first, cursor);
            return result;
        }
    }

    private final class Container implements AutoCloseable {
        private final String id;

        Container(String name, @Nullable Checkout checkout) throws RpcFailure {
            try {
                id = control(createArgs(name, checkout).toArray(String[]::new));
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

    private List<String> createArgs(String name, @Nullable Checkout checkout) {
        boolean test = checkout != null && checkout.test() != null;
        var args = new ArrayList<>(List.of("create", "--name", name, "--label", LABEL + "=" + scope, "--init"));
        if (!test) {
            args.add("--interactive");
        }
        args.addAll(List.of("--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges"));
        args.addAll(List.of("--no-healthcheck", "--restart=no", "--pull=never"));
        args.addAll(List.of("--log-driver=none", "--user", user, "--workdir", "/workspace", "--network", test ? "none" : network));
        args.addAll(List.of("--cpus=2", "--memory=2g", "--memory-swap=2g", "--pids-limit=128"));
        args.addAll(List.of("--shm-size=32m", "--ulimit", "nofile=1024:1024"));
        var resume = checkout == null ? null : checkout.resume();
        if (resume == null) {
            args.addAll(List.of("--tmpfs", tmpfs("/workspace", "512m", true)));
        } else {
            args.addAll(List.of("--mount", bind(resume.attempt().workspace(), "/workspace", false), "--mount", bind(resume
                    .attempt()
                    .sessions(), "/dispatch-sessions", false), "--env", "PI_BRIDGE_DURABLE_SESSION=1"));
            String accountHash = GithubStore.hash(Objects.requireNonNull(resumeAccount));
            args.addAll(List.of("--env", "PI_BRIDGE_CODEX_ACCOUNT_HASH=" + accountHash));
            if (resume.priorBudget() != null) {
                args.addAll(List.of("--env", "PI_BRIDGE_PREVIOUS_BUDGET=" + resume.priorBudget()));
            }
        }
        args.addAll(List.of("--tmpfs", tmpfs("/home/worker", "64m", true)));
        args.addAll(List.of("--tmpfs", tmpfs("/tmp", "128m", true), "--tmpfs", tmpfs("/pi-agent", "16m", false)));
        if (checkout != null) {
            args.addAll(List.of("--ulimit", "fsize=67108864:67108864", "--mount", bind(checkout.source(), "/dispatch-source", true)));
            args.addAll(List.of("--tmpfs", tmpfs("/maven-local", "512m", true)));
            args.addAll(List.of("--env", "MAVEN_OPTS=-Dmaven.repo.local=/maven-local", "--env", "npm_config_cache=/tmp/npm"));
            if (test) {
                args.addAll(List.of("--entrypoint", "/usr/local/bin/pi-bridge-worker", imageId, "--bridge-test", checkout.commit()));
                args.addAll(Objects.requireNonNull(checkout.test()));
                return args;
            }
            args.addAll(List.of("--mount", bind(Objects.requireNonNull(checkout.patch()), "/dispatch.patch", false)));
            args.addAll(List.of("--mount", bind(Objects.requireNonNull(checkout.ledger()), "/dispatch-budget", false)));
            args.addAll(List.of("--env", "PI_BRIDGE_CODING_LIMITS=" + codingBudget().limits()));
            args.addAll(List.of("--mount", bind(auth, "/dispatch-auth.json", true)));
        } else {
            args.addAll(List.of("--mount", "type=volume,source=pibridge-cache-" + scope + ",target=/cache"));
            args.addAll(List.of("--mount", bind(auth, "/pi-agent/auth.json", false)));
        }
        if (key != null && knownHosts != null) {
            args.addAll(List.of("--mount", bind(key, "/credentials/git_key", true)));
            args.addAll(List.of("--mount", bind(knownHosts, "/credentials/known_hosts", true)));
        }
        boolean automaticResume = resume != null && resume.automatic();
        boolean budgetEntrypoint = checkout != null && !automaticResume;
        String entrypoint = budgetEntrypoint ? "/usr/local/bin/pi-bridge-budget-worker" : "/usr/local/bin/pi-bridge-worker";
        args.addAll(List.of("--entrypoint", entrypoint, imageId));
        if (automaticResume) {
            args.add("--bridge-code-quota-v2");
        }
        if (checkout != null) {
            args.add(checkout.commit());
        }
        args.addAll(List.of("--mode", "rpc"));
        if (resume == null) {
            args.add("--no-session");
        } else {
            args.addAll(List.of("--session-dir", "/dispatch-sessions", "--thinking", "low"));
            if (resume.session().file() == null) {
                args.addAll(List.of("--session-id", resume.session().id()));
            } else {
                args.addAll(List.of("--session", Objects.requireNonNull(resume.session().file())));
            }
        }
        args.addAll(List.of("--no-extensions", "--no-mcp", "--no-approve", "--offline"));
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
                throw new Failure("Docker ps returned invalid container IDs; check Docker CLI compatibility before recovery");
            }
            var args = new ArrayList<>(List.of("rm", "--force", "--volumes", "--"));
            args.addAll(ids);
            control(args.toArray(String[]::new));
        }
    }

    private void verifyCredentials() throws Failure {
        if (github) {
            verifyFile("PI_BRIDGE_GITHUB_AUTH_FILE", auth, 0400, 07177, "0400 or 0600");
        } else {
            verifyFile("PI_BRIDGE_DOCKER_AUTH_FILE", auth, 0600, 07177, "0600");
        }
        if (key != null && knownHosts != null) {
            verifyFile("PI_BRIDGE_DOCKER_SSH_KEY", key, 0400, 07177, "0400 or 0600");
            verifyFile("PI_BRIDGE_DOCKER_KNOWN_HOSTS", knownHosts, 0400, 0033, "owner-readable, with no group/other write or execute bits");
        }
    }

    private void verifyFile(String option, Path file, int required, int forbidden, String permissions) throws Failure {
        try {
            if (!file.equals(file.toRealPath())) {
                throw new Failure(option + " must be a canonical path without symbolic links");
            }
            var attributes = Files.readAttributes(file, "unix:mode,uid,nlink");
            boolean singleLink = Integer.valueOf(1).equals(attributes.get("nlink"));
            if (!(attributes.get("mode") instanceof Integer mode) || (mode & 0170000) != 0100000 || !singleLink) {
                throw new Failure(option + " must be a regular file with exactly one hard link");
            }
            if (!user.startsWith(attributes.get("uid") + ":")) {
                throw new Failure(option + " owner UID must match the Docker image USER UID");
            }
            if ((mode & required) != required || (mode & forbidden) != 0) {
                throw new Failure(option + " permissions must be " + permissions);
            }
            boolean needsWrite = (required & 0200) != 0;
            if (!Files.isReadable(file) || (needsWrite && !Files.isWritable(file))) {
                String access = needsWrite ? "readable and writable" : "readable";
                throw new Failure(option + " must be " + access + " by the bridge account; check filesystem access");
            }
        } catch (Failure e) {
            throw e;
        } catch (IOException | SecurityException | UnsupportedOperationException e) {
            throw new Failure("cannot inspect " + option + "; check that the file exists and its parent directories are accessible");
        }
    }

    private static Path absolute(String option, @Nullable String value) {
        if (value != null && value.chars().noneMatch(ch -> ch == ',' || ch == '"' || Character.isISOControl(ch))) {
            Path path = Path.of(value);
            if (path.isAbsolute() && path.equals(path.normalize()) && path.getParent() != null) {
                return path;
            }
        }
        throw new InvalidOptions(option + " must be a normalized absolute file path without commas, quotes or control characters");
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

    private String control(String... args) throws Failure {
        String operation = switch (args[0]) {
            case "info" -> "Docker info";
            case "image" -> "Docker image inspect";
            case "ps" -> "Docker ps (queue recovery)";
            case "rm" -> "Docker rm (container cleanup)";
            case "create" -> "Docker create";
            default -> throw new IllegalStateException();
        };
        Process process;
        try {
            process = command(args)
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException | SecurityException e) {
            throw new Failure("cannot launch the Docker CLI; check that /usr/bin/docker is installed and executable");
        }
        var output = new FutureTask<>(() -> process.getInputStream().readNBytes(CONTROL_LIMIT + 1));
        Thread reader = Thread.ofVirtual().name("docker-control").start(output);
        long until = System.nanoTime() + CONTROL_TIMEOUT.toNanos();
        // Cleanup (and an in-flight create) must finish even after the attempt is interrupted.
        boolean interrupted = Thread.interrupted();
        try {
            while (System.nanoTime() < until) {
                try {
                    if (!reader.join(Duration.ofNanos(remaining(until)))) {
                        break;
                    }
                    byte[] bytes = output.resultNow();
                    if (bytes.length > CONTROL_LIMIT) {
                        throw new Failure(operation + " exceeded the control output limit; check Docker CLI and daemon compatibility");
                    }
                    if (!process.waitFor(remaining(until), TimeUnit.NANOSECONDS)) {
                        break;
                    }
                    if (process.exitValue() != 0) {
                        String advice = switch (args[0]) {
                            case "info", "ps", "rm" -> "check the daemon and access to PI_BRIDGE_DOCKER_SOCKET";
                            case "image" -> "check that the image exists on the selected daemon and the CLI supports its metadata";
                            default -> "check the daemon and worker image";
                        };
                        throw new Failure(operation + " exited with code " + process.exitValue() + "; " + advice);
                    }
                    return new String(bytes, StandardCharsets.UTF_8).strip();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (IllegalStateException e) {
                    throw new Failure(operation + " output could not be read; check the Docker CLI");
                }
            }
            throw new Failure(operation + " timed out after " + CONTROL_TIMEOUT.toSeconds() + " seconds; check daemon responsiveness");
        } finally {
            process.destroyForcibly();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
