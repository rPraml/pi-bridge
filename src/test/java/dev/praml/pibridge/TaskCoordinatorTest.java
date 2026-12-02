package dev.praml.pibridge;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskCoordinatorTest {
    private static final String ORIGINAL = "Original synthetic assignment";
    private static final String BRANCH = "pi-bridge/issue-12";
    private static final String ORIGIN = "https://github.com/owner/repo.git";
    @TempDir
    Path temp;
    private Path root;
    private Path clone;
    private Path seed;
    private Path pi;
    private Path agent;
    private Path gh;
    private int logNumber;

    @BeforeEach
    void setup() throws Exception {
        var privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        root = Files.createDirectory(temp.resolve("root"), privateMode);
        seed = Files.createDirectory(temp.resolve("remote"));
        git(seed, "init", "-b", "main");
        git(seed, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "--allow-empty", "-m", "seed");
        clone = temp.resolve("clone");
        git(temp, "clone", seed.toString(), clone.toString());
        git(clone, "remote", "set-url", "origin", ORIGIN);
        git(clone, "config", "url." + seed.toUri() + ".insteadOf", ORIGIN);
        agent = Files.createDirectory(temp.resolve("agent"));
        gh = executable("gh", """
                #!/usr/bin/python3
                import json, pathlib, sys, urllib.parse
                root = pathlib.Path(__file__).parent
                assert sys.argv[1] == 'api' and not any('POST' in a for a in sys.argv)
                path = urllib.parse.urlsplit(sys.argv[-1])
                if path.path == '/repos/owner/repo':
                    body = dict(id=123, full_name='owner/repo', default_branch='main')
                else:
                    assert path.path == '/repos/owner/repo/pulls'
                    assert urllib.parse.parse_qs(path.query)['head'] == ['owner:pi-bridge/issue-12']
                    prs = root / 'prs'
                    body = json.loads(prs.read_text()) if prs.exists() else []
                print('HTTP/2 200 OK\\nContent-Type: application/json\\n')
                print(json.dumps(body))
                """);
        pi = executable("pi", """
                #!/usr/bin/python3
                import json, os, pathlib, sys, time
                root = pathlib.Path(__file__).parent
                args = sys.argv[1:]
                def arg(name):
                    return args[args.index(name) + 1]
                def send(**data):
                    print(json.dumps(data), flush=True)
                def wait():
                    while not (root / 'release').exists():
                        time.sleep(.025)
                mode = (root / 'mode').read_text() if (root / 'mode').exists() else ''
                resumed = '--session' in args
                if resumed:
                    file = pathlib.Path(arg('--session'))
                    ident = json.loads(file.read_text().splitlines()[0])['id']
                else:
                    ident = arg('--session-id')
                    file = pathlib.Path(arg('--session-dir')) / 'session.jsonl'
                for line in sys.stdin:
                    c = json.loads(line)
                    kind = c['type']
                    ack = dict(id=c['id'], type='response', command=kind, success=True)
                    if kind == 'get_state':
                        send(**ack, data=dict(sessionId=ident, sessionFile=str(file), isStreaming=False,
                             isCompacting=False, pendingMessageCount=0, thinkingLevel=arg('--thinking'),
                             model=dict(provider=arg('--provider'), id=arg('--model'))))
                    elif kind == 'set_auto_retry':
                        if mode == 'starting':
                            (root / 'pi-pid').write_text(str(os.getpid()))
                            wait()
                        send(**ack)
                    elif kind == 'prompt':
                        with (root / 'prompts').open('a') as log:
                            log.write(json.dumps(dict(resumed=resumed, file=str(file), prompt=c['message'])) + '\\n')
                        if not resumed:
                            file.write_text(json.dumps(dict(type='session', id=ident, cwd=os.getcwd())) + '\\n')
                        with file.open('a') as transcript:
                            transcript.write(json.dumps(dict(type='message', message=dict(role='user', content=c['message']))) + '\\n')
                            if mode == 'terminal':
                                message = dict(role='assistant', stopReason='stop')
                                transcript.write(json.dumps(dict(type='message', message=message)) + '\\n')
                        send(**ack, data=dict(disposition='started'))
                        send(type='agent_start')
                        if mode in ('block', 'terminal'):
                            (root / 'pi-pid').write_text(str(os.getpid()))
                            wait()
                        send(type='message_end', message=dict(role='assistant', stopReason='stop', content=[]))
                        send(type='agent_settled', aborted=False)
                    elif kind == 'get_session_stats':
                        send(**ack, data={})
                    else:
                        raise AssertionError(kind)
                """);
    }

    @Test
    void duplicateSubmissionAndRepeatedRunsNeverReexecute() throws Exception {
        assertEquals(0, run(ORIGINAL, "--submit").code());
        assertEquals(0, run(ORIGINAL, "--submit").code());
        assertEquals(1, run("Different assignment", "--submit").code());
        assertEquals(0, run(null).code());
        assertEquals(TaskStore.State.DONE, task().task().state());
        assertEquals(1, prompts().size());
    }

    @Test
    void sigtermInterruptsPiAndReusesCheckoutAndExactSession() throws Exception {
        Files.writeString(temp.resolve("mode"), "block");
        try (var first = start(ORIGINAL, "--submit")) {
            var child = awaitPi();
            String session = task().task().sessionPath();
            assertNotNull(session);
            Files.writeString(Path.of(task().task().worktree()).resolve("dirty"), "preserve this");
            var competing = run(null);
            assertEquals(1, competing.code());
            assertTrue(competing.output().contains("owns this installation"), competing.output());
            first.process().destroy();
            first.await();
            assertFalse(child.isAlive());
            assertEquals(TaskStore.State.INTERRUPTED, task().task().state());
            Files.delete(temp.resolve("mode"));
            assertEquals(0, run(null).code());
            assertEquals(session, task().task().sessionPath());
            assertEquals("preserve this", Files.readString(Path.of(task().task().worktree()).resolve("dirty")));
            assertEquals(2, prompts().size());
            var second = PiRpc.JSON.readTree(prompts().getLast());
            assertTrue(second.path("resumed").booleanValue());
            assertFalse(second.path("prompt").stringValue().contains(ORIGINAL));
            assertEquals(session, second.path("file").stringValue());
        }
    }

    @Test
    void sigkillReleasesLockButSurvivingPiBlocksRecoveryThenPrIsAdopted() throws Exception {
        Files.writeString(temp.resolve("mode"), "block");
        try (var first = start(ORIGINAL, "--submit")) {
            var child = awaitPi();
            try {
                first.process().destroyForcibly();
                first.await();
                writePr("closed", 123);
                var attempt = run(null, "--confirm-stopped");
                assertEquals(1, attempt.code());
                assertTrue(attempt.output().contains("PID may still be alive"), attempt.output());
                assertEquals(TaskStore.State.RUNNING, task().task().state());
            } finally {
                stop(child);
            }
            var attempt = run(null);
            assertEquals(1, attempt.code());
            assertTrue(attempt.output().contains("Same-boot crash"), attempt.output());
            assertEquals(0, run(null, "--confirm-stopped").code());
            assertEquals(42L, task().task().prNumber());
            assertEquals(1, prompts().size());
        }
    }

    @Test
    void rebootAfterPredispatchCrashReusesEmptySessionSlot() throws Exception {
        Files.writeString(temp.resolve("mode"), "starting");
        try (var first = start(ORIGINAL, "--submit")) {
            var child = awaitPi();
            try {
                assertEquals(TaskStore.State.STARTING, task().task().state());
                first.process().destroyForcibly();
                first.await();
            } finally {
                stop(child);
            }
            simulateReboot();
            Files.delete(temp.resolve("mode"));
            assertEquals(0, run(null).code());
            assertEquals(1, prompts().size());
            assertEquals(TaskStore.State.DONE, task().task().state());
        }
    }

    @Test
    void rebootWithTerminalTranscriptNeverReplaysTheAssignment() throws Exception {
        Files.writeString(temp.resolve("mode"), "terminal");
        try (var first = start(ORIGINAL, "--submit")) {
            var child = awaitPi();
            try {
                first.process().destroyForcibly();
                first.await();
            } finally {
                stop(child);
            }
            simulateReboot();
            assertEquals(1, run(null).code());
            assertEquals(TaskStore.State.RECOVERY_REQUIRED, task().task().state());
            assertEquals(1, prompts().size());
        }
    }

    @Test
    void recoversPartialWorktreeCreationUsingThePersistedBase() throws Exception {
        String base = git(clone, "rev-parse", "HEAD").strip();
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            var checkout = root.resolve("worktrees/issue-12");
            var task = store.enqueue("owner/repo", 12, BRANCH, checkout, ORIGINAL);
            var checkpoint = new TaskStore.Checkpoint(base, "12345678-4321-4321-abcd-123456789abc", 0, 0, null, null);
            store.advance(task, TaskStore.State.PREPARING, checkpoint);
        }
        git(clone, "branch", BRANCH, base); // Crash after branch creation, before Git registers the checkout.
        git(seed, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "--allow-empty", "-m", "remote moved");
        assertEquals(0, run(null).code());
        assertEquals(base, git(Path.of(task().task().worktree()), "rev-parse", "HEAD").strip());
        assertEquals(1, prompts().size());
    }

    @Test
    void rebootContinuesAnIncompleteSessionWithoutReplayingTheOriginal() throws Exception {
        Files.writeString(temp.resolve("mode"), "block");
        try (var first = start(ORIGINAL, "--submit")) {
            var child = awaitPi();
            try {
                first.process().destroyForcibly();
                first.await();
            } finally {
                stop(child);
            }
            String saved = task().task().sessionPath();
            simulateReboot();
            Files.delete(temp.resolve("mode"));
            assertEquals(0, run(null).code());
            assertEquals(1, task().continuations());
            assertEquals(saved, task().task().sessionPath());
            assertEquals(2, prompts().size());
            assertFalse(prompts().getLast().contains(ORIGINAL));
        }
    }

    @Test
    void conflictingGitAndGithubEvidenceDoNotStartPi() throws Exception {
        writePr("open", 999);
        var foreign = run(ORIGINAL, "--submit");
        assertEquals(1, foreign.code());
        assertTrue(foreign.output().contains("Ambiguous GitHub"), foreign.output());
        Files.delete(temp.resolve("prs"));
        git(seed, "branch", BRANCH);
        var missing = run(null);
        assertEquals(1, missing.code());
        assertTrue(missing.output().contains("Remote task branch"), missing.output());
        assertEquals(TaskStore.State.PENDING, task().task().state());
        assertFalse(Files.exists(temp.resolve("prompts")));
    }

    private void simulateReboot() throws Exception {
        var url = "jdbc:sqlite:" + root.resolve("tasks.sqlite");
        try (var database = java.sql.DriverManager.getConnection(url); var update = database.createStatement()) {
            assertEquals(1, update.executeUpdate("UPDATE v2_execution SET boot='12345678-4321-4321-abcd-123456789abc'"));
        }
    }

    private TaskStore.Execution task() throws Exception {
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            return store.execution(store.find("owner/repo", 12).orElseThrow().id());
        }
    }

    private void writePr(String state, long headId) throws IOException {
        var entries = PiRpc.JSON.createArrayNode();
        var pr = entries.addObject().put("number", 42).put("state", state);
        pr.putObject("head").put("ref", BRANCH).putObject("repo").put("id", headId);
        pr.putObject("base").put("ref", "main").putObject("repo").put("id", 123);
        Files.writeString(temp.resolve("prs"), PiRpc.JSON.writeValueAsString(entries));
    }

    private List<String> prompts() throws IOException {
        return Files.readAllLines(temp.resolve("prompts"));
    }

    private ProcessHandle awaitPi() throws Exception {
        Path pid = temp.resolve("pi-pid");
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while ((!Files.exists(pid) || Files.size(pid) == 0) && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertTrue(Files.exists(pid), () -> "Pi did not reach fixture stop: " + output());
        return ProcessHandle.of(Long.parseLong(Files.readString(pid))).orElseThrow();
    }

    private static void stop(ProcessHandle child) throws Exception {
        child.destroyForcibly();
        child.onExit().get(10, TimeUnit.SECONDS);
    }

    private Path executable(String name, String script) throws IOException {
        Path path = Files.writeString(temp.resolve(name), script);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }

    private String output() {
        try {
            return Files.readString(temp.resolve("run-1.log"));
        } catch (IOException e) {
            return "No output";
        }
    }

    private Result run(@Nullable String input, String... tail) throws Exception {
        try (var command = start(input, tail)) {
            return command.await();
        }
    }

    private Command start(@Nullable String input, String... tail) throws IOException {
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var args = new ArrayList<>(List.of(java.toString(), "--enable-native-access=ALL-UNNAMED"));
        ManagementFactory
                .getRuntimeMXBean()
                .getInputArguments()
                .stream()
                .filter(arg -> arg.startsWith("-javaagent:") && arg.contains("jacoco"))
                .forEach(args::add);
        args.addAll(List.of("-cp", System.getProperty("java.class.path"), PiBridge.class.getName(), "coordinator", "run"));
        args.addAll(List.of(root.toString(), clone.toString(), "owner/repo", "123", "main"));
        args.addAll(List.of(pi.toString(), agent.toString(), "test", "model", "high", "12"));
        args.addAll(List.of(tail));
        Path output = temp.resolve("run-" + ++logNumber + ".log");
        var builder = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().put("PI_BRIDGE_GH", gh.toString());
        var process = builder.start();
        try (var stdin = process.getOutputStream()) {
            if (input != null) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
        }
        return new Command(process, output);
    }

    private static String git(Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        var child = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, child.exitValue(), output);
            return output;
        } finally {
            child.destroyForcibly();
        }
    }

    private record Result(int code, String output) {
    }

    private record Command(Process process, Path output) implements AutoCloseable {
        Result await() throws Exception {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "v2 fixture did not stop");
            return new Result(process.exitValue(), Files.readString(output));
        }

        @Override
        public void close() {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
