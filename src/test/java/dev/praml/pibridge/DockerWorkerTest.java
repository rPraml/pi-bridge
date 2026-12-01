package dev.praml.pibridge;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static dev.praml.pibridge.TaskQueue.State.INTERRUPTED;
import static dev.praml.pibridge.TaskQueue.State.QUEUED;
import static dev.praml.pibridge.TaskQueue.State.RUNNING;
import static dev.praml.pibridge.TaskQueue.State.SUCCEEDED;
import static java.nio.file.attribute.PosixFilePermissions.fromString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
class DockerWorkerTest {
    private static final String ID = "a".repeat(64);
    private static final String ENGINE = "test-engine true true true true null";
    @TempDir
    Path temp;
    private final Map<String, String> env = new HashMap<>();
    private Path auth;
    private Path docker;
    private QueueDatabase db;
    private TaskQueue queue;
    private String imageMetadata;

    @BeforeEach
    void prepare() throws Exception {
        Path socket = temp.resolve("docker.sock");
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
        }
        auth = file("auth.json", "{}", "rw-------");
        Path alias = Files.createSymbolicLink(temp.resolve("socket-alias"), socket);
        env.put("PI_BRIDGE_DOCKER_SOCKET", alias.toString());
        env.put("PI_BRIDGE_DOCKER_AUTH_FILE", auth.toString());
        imageMetadata = "sha256:" + ID + " " + Files.getAttribute(auth, "unix:uid") + ":12345 null";
        docker = file("docker", """
                #!/bin/sh
                set -eu
                cd "$(dirname "$0")"
                printf '%%s\\n' "$*" >> calls
                [ "$1" = --config ] && [ "$2" = /dev/null ] && [ "$3" = --host ] || exit 1
                [ "$4" = "unix://$(pwd -P)/docker.sock" ] || exit 1
                [ -z "${HOME+x}${DOCKER_HOST+x}${DOCKER_CONTEXT+x}${DOCKER_API_VERSION+x}" ] || exit 1
                shift 4
                case "$1" in
                    info)
                        if [ -f stallInfo ]; then exec /bin/sleep 60; fi
                        cat engine ;;
                    image)
                        if [ -f failImage ]; then echo 'synthetic-untrusted-stderr' >&2; exit 7; fi
                        # Docker 29 omits Volumes when unset; dotted lookup would fail at template evaluation.
                        case "$4" in *'index .Config "Volumes"'*) cat image ;; *) exit 1 ;; esac ;;
                    ps) [ ! -f containers ] || cat containers ;;
                    create)
                        if [ -f failCreate ]; then exit 1; fi
                        if [ -f badCreate ]; then echo 'not an id'; exit 0; fi
                        echo '%1$s' | tee containers ;;
                    start)
                        [ "$2 $3 $4" = '--attach --interactive %1$s' ] || exit 2
                        read -r line
                        printf '%%s\\n' '{"id":"1","command":"prompt","type":"response","success":true,"data":{"disposition":"handled"}}'
                        if [ -f failStart ]; then exit 1; fi
                        ! read -r rest ;;
                    rm)
                        if [ -f failRemove ]; then exit 1; fi
                        [ "$2 $3 $4 $5" = '--force --volumes -- %1$s' ] || exit 2
                        rm -f containers ;;
                    *) exit 1 ;;
                esac
                """.formatted(ID), "rwx------");
        Files.writeString(temp.resolve("engine"), ENGINE);
        Files.writeString(temp.resolve("image"), imageMetadata);
        db = new QueueDatabase(temp.resolve("queue"));
        queue = new TaskQueue(db);
    }

    @Test
    void githubTimeoutDefaultsToOneHourAndKeepsLocalLimits() {
        assertEquals(Duration.ofHours(1), DockerWorker.githubTimeout(null));
        assertEquals(Duration.ofSeconds(1), DockerWorker.githubTimeout("1"));
        assertEquals(Duration.ofHours(2), DockerWorker.githubTimeout("7200"));
        for (String invalid : List.of("0", "7201", "-1", "", "many", "99999999999")) {
            assertThrows(DockerWorker.InvalidOptions.class, () -> DockerWorker.githubTimeout(invalid));
        }
        assertThrows(DockerWorker.InvalidOptions.class, () -> DockerWorker.configure("test:local", env, "301", docker));
    }

    @Test
    void recoversOnlyTheBoundQueueThenExecutesWithExplicitMountsAndRemovesById() throws Exception {
        env.put("PI_BRIDGE_DOCKER_SSH_KEY", file("git key", "synthetic", "r--------").toString());
        env.put("PI_BRIDGE_DOCKER_KNOWN_HOSTS", file("known_hosts", "synthetic", "rw-r--r--").toString());
        env.put("PI_BRIDGE_DOCKER_MODEL", "provider/test+model");
        Files.writeString(temp.resolve("containers"), ID);
        var worker = worker();
        worker.prepare(queue);
        assertFalse(Files.exists(temp.resolve("containers")));
        var claim = claim("positive");
        assertEquals("handled", worker.run(claim).path("status").stringValue());
        assertFalse(Files.exists(temp.resolve("containers")));
        var calls = Files.readString(temp.resolve("calls"));
        assertTrue(calls.contains("ps --all --quiet --no-trunc --filter label=dev.praml.pi-bridge.queue="));
        assertTrue(calls.contains("--read-only --cap-drop=ALL --security-opt=no-new-privileges"));
        assertTrue(calls.contains("target=/credentials/git_key,readonly"));
        assertTrue(calls.contains("target=/credentials/known_hosts,readonly"));
        assertTrue(calls.contains("target=/pi-agent/auth.json --mount"));
        assertTrue(calls.contains("--no-extensions --no-mcp --no-approve"));
        assertTrue(calls.contains("--model provider/test+model"));
        assertTrue(calls.endsWith("rm --force --volumes -- " + ID + "\n"));
        assertFalse(calls.contains("target=/run/docker.sock"));
    }

    @Test
    void ambiguousCreateIsNeverStartedEvenWhenCleanupAlsoFails() throws Exception {
        var worker = worker();
        worker.prepare(queue);
        var task = claim("create");
        for (String failure : new String[]{"badCreate", "failCreate"}) {
            var marker = Files.createFile(temp.resolve(failure));
            assertEquals(RpcFailure.Kind.CLEANUP, assertThrows(RpcFailure.class, () -> worker.run(task)).kind);
            Files.delete(marker);
        }
        Files.createFile(temp.resolve("failCreate"));
        Files.createFile(temp.resolve("failRemove"));
        Files.writeString(temp.resolve("containers"), ID);
        assertEquals(RpcFailure.Kind.CLEANUP, assertThrows(RpcFailure.class, () -> worker.run(task)).kind);
        var calls = Files.readString(temp.resolve("calls"));
        assertFalse(calls.contains("start --attach"));
        assertTrue(calls.contains("--filter name=^/pibridge-"));
    }

    @Test
    void stopsBeforeBacklogOnUnconfirmedRemovalAndReconcilesOnRestart() throws Exception {
        var first = queue.submit("first", null, "synthetic");
        var second = queue.submit("second", null, "synthetic");
        Path failing = Files.createFile(temp.resolve("failRemove"));
        var err = new ByteArrayOutputStream();
        var log = new PrintStream(err, true, StandardCharsets.UTF_8);
        var one = new LocalWorker(worker(), log);
        assertThrows(java.io.IOException.class, () -> one.run(db));
        assertEquals(RUNNING, queue.status(first.id()).task().state());
        assertEquals(QUEUED, queue.status(second.id()).task().state());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("removal not confirmed"));
        assertThrows(java.io.IOException.class, () -> new LocalWorker(worker(), log).run(db));
        assertEquals(RUNNING, queue.status(first.id()).task().state());
        Files.delete(failing);

        var two = new LocalWorker(worker(), log);
        var run = new FutureTask<>(() -> {
            assertThrows(InterruptedException.class, () -> two.run(db));
            return null;
        });
        Thread thread = Thread.ofPlatform().daemon().start(run);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && queue.status(second.id()).task().state() != SUCCEEDED) {
                Thread.sleep(20);
            }
            assertEquals(INTERRUPTED, queue.status(first.id()).task().state());
            assertEquals(SUCCEEDED, queue.status(second.id()).task().state());
            assertFalse(Files.exists(temp.resolve("containers")));
        } finally {
            thread.interrupt();
            run.get(6, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsUnusableEngineImageAndMalformedRecoveryResults() throws Exception {
        String rootless = ENGINE.replace("null", "[\"name=rootless\"]");
        String userns = rootless.replace("rootless", "userns");
        for (String bad : List.of("", ENGINE.replace("test-engine", "bad/id"))) {
            refuses("engine metadata", "engine", bad);
        }
        String[] limits = {"memory", "swap", "CPU quota", "PID"};
        for (int i = 0; i < limits.length; i++) {
            String[] fields = ENGINE.split(" ");
            fields[i + 1] = "false";
            refuses(limits[i] + " limits", "engine", String.join(" ", fields));
        }
        for (String bad : List.of(rootless, userns)) {
            refuses("rootless mode or user namespace remapping", "engine", bad);
        }
        Files.writeString(temp.resolve("engine"), ENGINE);
        refuses("Docker ps returned invalid container IDs", "containers", "not a container id");
        Files.delete(temp.resolve("containers"));
        Files.writeString(temp.resolve("containers"), ID);
        var failRemove = Files.createFile(temp.resolve("failRemove"));
        assertTrue(failureMessage(() -> worker().prepare(queue)).contains("Docker rm"));
        Files.delete(failRemove);
        Files.delete(temp.resolve("containers"));
        String prefix = imageMetadata.replace("sha256:", "other:");
        String volume = imageMetadata.replace("null", "{\"/host\":{}}");
        String rootUser = "sha256:" + ID + " 0:0 null";
        for (String bad : List.of("", "other " + imageMetadata, prefix, "sha256:abc 123:123 null")) {
            refuses("invalid image metadata", "image", bad);
        }
        refuses("numeric non-root USER", "image", rootUser);
        refuses("numeric non-root USER", "image", "sha256:" + ID + "  null");
        refuses("must not declare VOLUME mounts", "image", volume);
        int otherUid = (Integer) Files.getAttribute(auth, "unix:uid") + 1;
        refuses("owner UID must match", "image", "sha256:" + ID + " " + otherUid + ":12345 null");
        Files.writeString(temp.resolve("image"), imageMetadata.replace("null", "{}"));
        worker().prepare(queue);
        assertFalse(Files.readString(temp.resolve("calls")).contains("create --name"));
    }

    @Test
    void verifiesMountSourcesAndDoesNotLaunchWithAnInterruptedAttempt() throws Exception {
        var worker = worker();
        worker.prepare(queue);
        var task = claim("bad-source");
        Files.setPosixFilePermissions(auth, fromString("rw-r--r--"));
        assertTrue(failureMessage(() -> worker.run(task)).contains("permissions must be 0600"));
        Files.setPosixFilePermissions(auth, fromString("r--------"));
        assertThrows(java.io.IOException.class, () -> worker.run(task));
        Files.setPosixFilePermissions(auth, fromString("rw-------"));
        var link = Files.createLink(temp.resolve("hardlink"), auth);
        assertThrows(java.io.IOException.class, () -> worker.run(task));
        Files.delete(link);
        Path moved = Files.move(auth, temp.resolve("original"));
        Files.createSymbolicLink(auth, moved);
        assertThrows(java.io.IOException.class, () -> worker.run(task));
        Files.delete(auth);
        Files.move(moved, auth);
        Thread.currentThread().interrupt();
        try {
            assertEquals(RpcFailure.Kind.CANCELLED, assertThrows(RpcFailure.class, () -> worker.run(task)).kind);
        } finally {
            Thread.interrupted();
        }
        assertFalse(Files.readString(temp.resolve("calls")).contains("create --name"));
    }

    @Test
    void recoversAbandonedClaimAfterOrphanRemovalEvenWhenImageInspectionFails() throws Exception {
        var dockerWorker = worker();
        dockerWorker.prepare(queue);
        var claim = queue.transaction(true, connection -> {
            var task = TaskQueue.claimGithub(connection, "abandoned", "original");
            QuotaState.start(connection, task.id(), new QuotaState.Plan("/fixture", "group", "fixture/repo", 7, "digest", "pinned"));
            return task;
        });
        Files.writeString(temp.resolve("containers"), ID);
        Files.createFile(temp.resolve("failImage"));
        assertTrue(failureMessage(() -> worker().prepare(queue)).contains("Docker image inspect"));
        assertFalse(Files.exists(temp.resolve("containers")));
        assertEquals(TaskQueue.State.PAUSED_RECOVERY, queue.status(claim.id()).task().state());
        assertFalse(Files.readString(temp.resolve("calls")).contains("create --name"));
    }

    @Test
    void reportsControlFailuresWithoutForwardingDockerOutput() throws Exception {
        var missing = DockerWorker.configure("worker:test", env, "5", temp.resolve("synthetic-path"));
        var missingMessage = failureMessage(() -> missing.prepare(queue));
        assertTrue(missingMessage.contains("/usr/bin/docker is installed and executable"));
        assertFalse(missingMessage.contains("synthetic-path"));
        Files.createFile(temp.resolve("failImage"));
        var inspectMessage = failureMessage(() -> worker().prepare(queue));
        assertTrue(inspectMessage.contains("Docker image inspect exited with code 7"));
        assertFalse(inspectMessage.contains("synthetic-untrusted-stderr"));
        Files.createFile(temp.resolve("stallInfo"));
        assertTrue(failureMessage(() -> worker().prepare(queue)).contains("Docker info timed out after 4 seconds"));
        assertFalse(Files.readString(temp.resolve("calls")).contains("create --name"));
    }

    @Test
    void rejectsInvalidOptions() throws Exception {
        for (String image : new String[]{"--privileged", "two words"}) {
            assertThrows(IllegalArgumentException.class, () -> DockerWorker.configure(image, env, "1", docker));
        }
        invalid("PI_BRIDGE_DOCKER_AUTH_FILE", "auth.json");
        invalid("PI_BRIDGE_DOCKER_AUTH_FILE", temp.resolve("a,readonly").toString());
        invalid("PI_BRIDGE_DOCKER_AUTH_FILE", temp.resolve("..").resolve("auth.json").toString());
        invalid("PI_BRIDGE_DOCKER_AUTH_FILE", temp.resolve("wrong.json").toString());
        invalid("PI_BRIDGE_DOCKER_AUTH_FILE", "/");
        invalid("PI_BRIDGE_DOCKER_SOCKET", auth.toString());
        invalid("PI_BRIDGE_DOCKER_SSH_KEY", temp.resolve("missing-pair").toString());
        invalid("PI_BRIDGE_DOCKER_KNOWN_HOSTS", temp.resolve("missing-pair").toString());
        invalid("PI_BRIDGE_DOCKER_NETWORK", "host");
        invalid("PI_BRIDGE_DOCKER_MODEL", "--unexpected");
        var missingAuth = Map.of("PI_BRIDGE_DOCKER_SOCKET", env.getOrDefault("PI_BRIDGE_DOCKER_SOCKET", ""));
        var err = new ByteArrayOutputStream();
        var options = new HashMap<>(missingAuth);
        options.put("PI_BRIDGE_DOCKER_AUTH_FILE", "synthetic-private-path");
        String[] args = {"worker", "docker", "unused", "worker"};
        var log = new PrintStream(err, true, StandardCharsets.UTF_8);
        assertEquals(2, QueueCli.run(args, options, InputStream.nullInputStream(), System.out, log));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("PI_BRIDGE_DOCKER_AUTH_FILE must be a normalized absolute file path"));
        assertFalse(err.toString(StandardCharsets.UTF_8).contains("synthetic-private-path"));
        invalid("PI_BRIDGE_DOCKER_SOCKET", temp.resolve("missing.sock").toString());
    }

    private void refuses(String message, String name, String value) throws Exception {
        Files.writeString(temp.resolve(name), value);
        String failure = failureMessage(() -> worker().prepare(queue));
        assertTrue(failure.contains(message), failure);
    }

    private static String failureMessage(Executable action) {
        return Objects.requireNonNull(assertThrows(DockerWorker.Failure.class, action).getMessage());
    }

    private void invalid(String name, String value) {
        var options = new HashMap<>(env);
        options.put(name, value);
        assertThrows(IllegalArgumentException.class, () -> DockerWorker.configure("worker", options, "1", docker));
    }

    private DockerWorker worker() throws Exception {
        return DockerWorker.configure("worker:test", env, "5", docker);
    }

    private TaskQueue.Claim claim(String key) throws Exception {
        queue.submit(key, null, "synthetic");
        return Objects.requireNonNull(queue.claim("fixture"));
    }

    private Path file(String name, String content, String permissions) throws Exception {
        Path file = Files.writeString(temp.resolve(name), content);
        Files.setPosixFilePermissions(file, fromString(permissions));
        return file;
    }
}
