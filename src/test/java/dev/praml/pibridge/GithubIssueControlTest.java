package dev.praml.pibridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubIssueControlTest {
    private static final String REPO = "/repos/owner/repo";
    private static final String ISSUE = REPO + "/issues/7";
    private static final String BASELINE = "2026-01-01T00:00:00Z";
    private static final String ORIGIN = "https://github.com/owner/repo.git";
    @TempDir
    Path temp;
    private Path root;
    private Path config;
    private Path gh;
    private ObjectNode fixtures;
    private String diagnostic = "";

    @BeforeEach
    void setup() throws Exception {
        var privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        root = Files.createDirectory(temp.resolve("root"), privateMode);
        var seed = Files.createDirectory(temp.resolve("remote"));
        git(seed, "init", "-b", "main");
        git(seed, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "--allow-empty", "-m", "seed");
        Path clone = temp.resolve("clone");
        git(temp, "clone", seed.toString(), clone.toString());
        git(clone, "remote", "set-url", "origin", ORIGIN);
        git(clone, "config", "url." + seed.toUri() + ".insteadOf", ORIGIN);
        var agent = Files.createDirectory(temp.resolve("agent"));
        gh = executable("gh", """
                #!/usr/bin/python3
                import json, pathlib, sys, urllib.parse
                assert sys.argv[sys.argv.index('--method') + 1] == 'GET'
                base = pathlib.Path(__file__).parent
                path = urllib.parse.urlsplit(sys.argv[-1]).path
                data = json.loads((base / 'fixtures.json').read_text())[path]
                if isinstance(data, dict) and 'afterReads' in data:
                    counter = base / 'read-counter'
                    reads = int(counter.read_text()) if counter.exists() else 0
                    counter.write_text(str(reads + 1))
                    data = data['value'] if reads < data['afterReads'] else data.get('then', 503)
                status = data if isinstance(data,int) else 200
                print(f'HTTP/2 {status} Fixture\\nDate: Thu, 01 Jan 2026 00:00:00 GMT\\nContent-Type: application/json\\n')
                print(json.dumps(data if status == 200 else {'message':'temporary synthetic failure'}))
                """);
        var pi = executable("pi", """
                #!/usr/bin/python3
                import json, os, pathlib, sys
                args = sys.argv[1:]
                def arg(name):
                    return args[args.index(name) + 1]
                def send(**fields):
                    print(json.dumps(fields), flush=True)
                resumed = '--session' in args
                if resumed:
                    file = pathlib.Path(arg('--session'))
                    sid = json.loads(file.read_text().splitlines()[0])['id']
                else:
                    file = pathlib.Path(arg('--session-dir')) / 'session.jsonl'
                    sid = arg('--session-id')
                for line in sys.stdin:
                    command = json.loads(line)
                    kind = command['type']
                    ack = dict(id=command['id'], type='response', command=kind, success=True)
                    if kind == 'get_state':
                        (pathlib.Path(__file__).parent / 'pi-started').touch()
                        send(**ack, data=dict(sessionId=sid, sessionFile=str(file), isStreaming=False,
                             isCompacting=False, pendingMessageCount=0, thinkingLevel=arg('--thinking'),
                             model=dict(provider=arg('--provider'), id=arg('--model'))))
                    elif kind == 'set_auto_retry':
                        send(**ack)
                    elif kind == 'get_session_stats':
                        send(**ack, data={})
                    elif kind == 'prompt':
                        if not resumed:
                            file.write_text(json.dumps(dict(type='session', id=sid, cwd=os.getcwd())) + '\\n')
                        directory = pathlib.Path(__file__).parent
                        exiting = (directory / 'exit-after-prompt').exists()
                        with file.open('a') as transcript:
                            user = dict(role='user', content=command['message'])
                            transcript.write(json.dumps(dict(type='message', message=user)) + '\\n')
                            if not exiting:
                                message = dict(role='assistant', stopReason='stop')
                                transcript.write(json.dumps(dict(type='message', message=message)) + '\\n')
                        with (pathlib.Path(__file__).parent / 'prompts').open('a') as log:
                            record = dict(prompt=command['message'], resumed=resumed, file=str(file), model=arg('--model'))
                            log.write(json.dumps(record) + '\\n')
                        send(**ack, data=dict(disposition='started'))
                        send(type='agent_start')
                        if exiting:
                            sys.exit(1)
                        send(type='message_end', message=dict(role='assistant', stopReason='stop', content=[]))
                        send(type='agent_settled', aborted=False)
                    else:
                        raise AssertionError(kind)
                """);
        var json = PiRpc.JSON.createObjectNode().put("acceptNativeIssueExecution", true);
        var entry = json.putArray("repositories").addObject();
        entry.put("root", root.toString()).put("clone", clone.toString()).put("repository", "owner/repo");
        entry.put("repositoryId", 123).put("baseBranch", "main").put("pi", pi.toString()).put("agentDir", agent.toString());
        entry.putArray("users").add(42).add(43).add(99);
        var catalog = entry.putObject("models");
        catalog.putObject("normal").put("provider", "fake").put("id", "fake-default").putArray("thinking").add("low");
        catalog.putObject("other").put("provider", "fake").put("id", "fake-alternate").putArray("thinking").add("high").add("low");
        entry.putObject("defaults").put("model", "normal").put("thinking", "low").put("review", true).put("budget", 5);
        config = Files.writeString(temp.resolve("config.json"), json.toString());
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"));
        fixtures = PiRpc.JSON.createObjectNode();
        fixtures.putObject("/user").put("id", 99);
        fixtures.putObject(REPO).put("id", 123).put("full_name", "owner/repo").put("default_branch", "main");
        fixtures.putArray(REPO + "/issues").addObject().put("number", 7);
        fixtures.putArray(REPO + "/pulls");
        fixtures.putArray(ISSUE + "/comments");
        body("Implement a synthetic change.");
    }

    @Test
    void requiresNumericAuthorizedHumanAuthorAndApproverAndExcludesBridge() throws Exception {
        var pin = pin("Implement a synthetic change.");
        reactions(1, 43, 9);
        reactions(2, 43, 9);
        reactions(3, 99, 9);
        var bot = comment(4, 42, 4, pin);
        bot.putObject("user").put("id", 42).put("type", "Bot");
        comments(comment(1, 999, 1, pin), comment(2, 99, 2, pin), comment(3, 42, 3, pin), bot);
        reactions(4, 43, 9);
        assertEquals(0, poll(), diagnostic);
        assertTrue(prompts().isEmpty());
        assertFalse(hasTask());
        comments(comment(5, 42, 1, pin));
        reactions(5, 43, 9);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
        var defaults = last().options();
        assertEquals(new NativePiRunner.Profile("fake", "fake-default", "low"), defaults.profile());
        assertTrue(defaults.review());
        assertEquals(BigDecimal.valueOf(5), defaults.budget());
    }

    @Test
    void ignoresHistoryAndRequiresReactionStrictlyAfterLatestEdit() throws Exception {
        var pin = pin("Implement a synthetic change.");
        var revised = comment(11, 42, 2, pin).put("updated_at", time(5));
        comments(comment(10, 42, 0, pin), revised);
        reactions(10, 43, 6);
        reactions(11, 43, 5);
        assertEquals(0, poll(), diagnostic);
        assertFalse(hasTask());
        reactions(11, 43, 6);
        assertEquals(0, poll(), diagnostic);
        assertEquals(11, last().comment());
    }

    @Test
    void validatesModelThinkingReviewAndBudgetWithoutSilentlyChangingThem() throws Exception {
        String invalid = "model: unconfigured\nTake action.";
        body(invalid);
        comments(comment(16, 42, 1, pin(invalid)));
        reactions(16, 43, 2);
        assertEquals(0, poll(), diagnostic);
        assertTrue(diagnostic.contains("Model alias not configured"), diagnostic);
        assertFalse(hasTask());
        String valid = "model: other\nthinking: high\nreview: no\nbudget: 2.5\nDo the work.\n```\nmodel: example\n```";
        body(valid);
        comments(comment(17, 42, 3, pin(valid)));
        reactions(17, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertEquals(new NativePiRunner.Profile("fake", "fake-alternate", "high"), last().options().profile());
        assertFalse(last().options().review());
        assertEquals(new BigDecimal("2.5"), last().options().budget());
        String prompt = prompts().getFirst().path("prompt").stringValue();
        assertTrue(prompt.contains("Do the work.") && prompt.contains("model: example"));
        assertFalse(prompt.contains("model: other") || prompt.contains("budget: 2.5"));
    }

    @Test
    void orderedFollowUpsUseExactSessionAndAreDeduplicatedAcrossReopens() throws Exception {
        acceptInitial();
        String marker = "pi-bridge: continue\n";
        var first = comment(21, 43, 4, marker + "First follow-up.");
        var second = comment(22, 42, 4, marker + "Second follow-up.");
        comments(second, comment(23, 99, 5, marker + "Bridge output."), first, first);
        reactions(21, 42, 7);
        reactions(22, 43, 7);
        assertEquals(0, poll(), diagnostic);
        assertEquals(21, last().comment());
        assertEquals(0, poll(), diagnostic);
        assertEquals(22, last().comment());
        assertEquals(0, poll(), diagnostic);
        var prompts = prompts();
        assertEquals(3, prompts.size());
        for (var entry : prompts.subList(1, 3)) {
            assertTrue(entry.path("resumed").booleanValue());
            assertEquals(prompts.getFirst().path("file"), entry.path("file"));
        }
        assertTrue(prompts.get(1).path("prompt").stringValue().contains("First follow-up."));
        assertTrue(prompts.get(2).path("prompt").stringValue().contains("Second follow-up."));
    }

    @Test
    void followUpCannotChangeThePersistedOptions() throws Exception {
        acceptInitial();
        var invalid = comment(26, 42, 4, "pi-bridge: continue\nreview: no\nChange review.");
        comments(invalid, comment(27, 43, 5, "pi-bridge: continue\nKeep working."));
        reactions(26, 43, 6);
        reactions(27, 42, 7);
        assertEquals(0, poll(), diagnostic);
        assertTrue(diagnostic.contains("Follow-up cannot change"), diagnostic);
        assertEquals(27, last().comment());
        assertTrue(last().options().review());
        assertEquals(2, prompts().size());
    }

    @Test
    void changingTheBoundObserverFailsClosed() throws Exception {
        assertEquals(0, poll(), diagnostic);
        fixtures.putObject("/user").put("id", 100);
        comments(comment(30, 42, 4, pin("Implement a synthetic change.")));
        reactions(30, 43, 5);
        assertEquals(1, poll(), diagnostic);
        assertFalse(hasTask());
    }

    @Test
    void optInAndIssueSnapshotAreRequired() throws Exception {
        String body = "A deliberately changed body.";
        body(body);
        comments(comment(24, 42, 3, pin("Previous issue body.")));
        reactions(24, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertTrue(diagnostic.contains("Issue body changed"));
        assertFalse(hasTask());
        var json = (ObjectNode) PiRpc.JSON.readTree(Files.readString(config));
        json.put("acceptNativeIssueExecution", false);
        Files.writeString(config, json.toString());
        assertEquals(2, poll(), diagnostic);
        assertTrue(diagnostic.contains("explicit local opt-in"));
    }

    @Test
    void temporaryApiFailureAfterStagingDoesNotSendOrLoseTheApprovedEvent() throws Exception {
        var initial = comment(20, 42, 1, pin("Implement a synthetic change."));
        comments(initial);
        reactions(20, 43, 2);
        fixtures.putObject(commentPath(20)).put("afterReads", 1).set("value", initial);
        assertEquals(1, poll(), diagnostic);
        assertTrue(prompts().isEmpty());
        assertFalse(last().fenced());
        fixtures.set(commentPath(20), initial);
        assertEquals(0, poll(), diagnostic);
        assertTrue(last().fenced());
        assertEquals(1, prompts().size());
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
    }

    @Test
    void freshRevalidationRefusesRevocationAndLocalCommandCannotBypassIt() throws Exception {
        var initial = comment(20, 42, 1, pin("Implement a synthetic change."));
        comments(initial);
        reactions(20, 43, 2);
        fixtures.putObject(commentPath(20)).put("afterReads", 1).set("value", initial);
        assertEquals(1, poll(), diagnostic);
        fixtures.set(commentPath(20), initial);
        fixtures.putArray(commentPath(20) + "/reactions");
        assertEquals(1, poll(), diagnostic);
        assertTrue(diagnostic.contains("revision or approval changed"), diagnostic);
        assertTrue(prompts().isEmpty());
        var settings = IssueControlConfig.read(config).repositories().getFirst().coordinator();
        try (var coordinator = TaskCoordinator.open(root, settings, (repo, branch) -> null)) {
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> coordinator.run(7, null, false));
        }
    }

    @Test
    void revokedApprovalAfterPiStartedStillPreventsThePrompt() throws Exception {
        comments(comment(33, 42, 1, pin("Implement a synthetic change.")));
        reactions(33, 43, 2);
        String endpoint = commentPath(33) + "/reactions";
        var approval = fixtures.path(endpoint);
        var scripted = fixtures.putObject(endpoint).put("afterReads", 3);
        scripted.set("value", approval);
        scripted.putArray("then");
        assertEquals(1, poll(), diagnostic);
        assertTrue(Files.exists(temp.resolve("pi-started")));
        assertTrue(diagnostic.contains("prompt fence"), diagnostic);
        assertFalse(last().fenced());
        assertTrue(prompts().isEmpty());
        fixtures.set(endpoint, approval);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
    }

    @Test
    void damagedSessionCannotReceiveAnApprovedFollowUp() throws Exception {
        acceptInitial();
        var session = Path.of(prompts().getFirst().path("file").stringValue());
        Files.writeString(session, "{torn", java.nio.file.StandardOpenOption.APPEND);
        comments(comment(34, 42, 4, "pi-bridge: continue\nFollow-up."));
        reactions(34, 43, 5);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
        assertFalse(last().fenced());
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            assertEquals(TaskStore.State.RECOVERY_REQUIRED, store.find("owner/repo", 7).orElseThrow().state());
        }
    }

    @Test
    void fencedFollowUpIsNotReplayedAfterAnAbruptExit() throws Exception {
        acceptInitial();
        comments(comment(35, 42, 4, "pi-bridge: continue\nUnique follow-up instructions."));
        reactions(35, 43, 5);
        Files.createFile(temp.resolve("exit-after-prompt"));
        assertEquals(1, poll(), diagnostic);
        assertTrue(last().fenced());
        Files.delete(temp.resolve("exit-after-prompt"));
        assertEquals(0, cli("recover", config.toString(), "owner/repo", "7", "--confirm-stopped"), diagnostic);
        var observed = prompts();
        assertEquals(3, observed.size());
        var recovered = observed.getLast();
        assertEquals(observed.getFirst().path("file"), recovered.path("file"));
        String text = recovered.path("prompt").stringValue();
        assertTrue(text.contains("Continue the existing task"));
        assertFalse(text.contains("Unique follow-up instructions"));
    }

    @Test
    void explicitRecoveryCannotIgnoreAnotherUnsettledRepository() throws Exception {
        assertEquals(0, poll(), diagnostic);
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            var checkout = root.resolve("worktrees/issue-7");
            var task = store.enqueue("owner/repo", 7, "pi-bridge/issue-7", checkout, "synthetic");
            store.advance(task, TaskStore.State.PREPARING, new TaskStore.Checkpoint(null, null, 0, 0, null, null));
        }
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Path other = Files.createDirectory(temp.resolve("other-root"), mode);
        Path clone = temp.resolve("other-clone");
        git(temp, "clone", temp.resolve("remote").toString(), clone.toString());
        var json = (ObjectNode) PiRpc.JSON.readTree(Files.readString(config));
        var entries = json.withArray("repositories");
        var second = (ObjectNode) entries.path(0).deepCopy();
        second.put("root", other.toString()).put("clone", clone.toString()).put("repository", "owner/other").put("repositoryId", 124);
        entries.add(second);
        Files.writeString(config, json.toString());
        assertEquals(1, cli("recover", config.toString(), "owner/other", "7", "--confirm-stopped"), diagnostic);
        assertTrue(diagnostic.contains("other unsettled task"), diagnostic);
        assertTrue(prompts().isEmpty());
    }

    private void acceptInitial() throws Exception {
        comments(comment(20, 42, 1, pin("Implement a synthetic change.")));
        reactions(20, 43, 2);
        assertEquals(0, poll(), diagnostic);
    }

    private int poll() throws IOException {
        return cli("poll", config.toString(), "--once");
    }

    private int cli(String... arguments) throws IOException {
        Files.writeString(temp.resolve("fixtures.json"), fixtures.toString());
        var error = new ByteArrayOutputStream();
        int result;
        try (var err = new PrintStream(error, true, StandardCharsets.UTF_8)) {
            var args = new ArrayList<>(List.of("issues"));
            args.addAll(List.of(arguments));
            result = IssueControlCli.run(args.toArray(String[]::new), Map.of("PI_BRIDGE_GH", gh.toString()), err);
        }
        diagnostic = error.toString(StandardCharsets.UTF_8);
        return result;
    }

    private boolean hasTask() throws Exception {
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            return store.find("owner/repo", 7).isPresent();
        }
    }

    private IssueAssignment last() throws Exception {
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            var task = store.find("owner/repo", 7).orElseThrow();
            return store.latestIssueEvent(task.id()).orElseThrow();
        }
    }

    private List<JsonNode> prompts() throws IOException {
        var file = temp.resolve("prompts");
        if (!Files.exists(file)) {
            return List.of();
        }
        return Files.readAllLines(file).stream().map(line -> PiRpc.JSON.readTree(line)).toList();
    }

    private void body(String value) {
        fixtures.putObject(ISSUE).put("id", 700).put("number", 7).put("state", "open").put("body", value);
    }

    private void comments(ObjectNode... values) {
        var list = fixtures.putArray(ISSUE + "/comments");
        for (var value : values) {
            list.add(value);
            fixtures.set(commentPath(value.path("id").longValue()), value);
        }
    }

    private static ObjectNode comment(long id, long author, int at, String text) {
        var comment = PiRpc.JSON.createObjectNode().put("id", id).put("body", text);
        comment.put("created_at", time(at)).put("updated_at", time(at)).put("issue_url", "https://api.github.com" + ISSUE);
        comment.putObject("user").put("id", author).put("type", "User").put("login", "trusted-looking-name");
        return comment;
    }

    private void reactions(long comment, long actor, int at) {
        var reaction = fixtures.putArray(commentPath(comment) + "/reactions").addObject();
        reaction.put("id", 1000 + comment).put("content", "+1").put("created_at", time(at));
        reaction.putObject("user").put("id", actor).put("type", "User");
    }

    private static String pin(String raw) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        return "Issue-body-sha256: " + HexFormat.of().formatHex(digest);
    }

    private static String time(int seconds) {
        return Instant.parse(BASELINE).plusSeconds(seconds).toString();
    }

    private static String commentPath(long id) {
        return REPO + "/issues/comments/" + id;
    }

    private Path executable(String name, String script) throws IOException {
        Path path = Files.writeString(temp.resolve(name), script);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }

    private static void git(Path dir, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        var child = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue(), new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            child.destroyForcibly();
        }
    }
}
