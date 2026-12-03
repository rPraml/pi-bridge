package dev.praml.pibridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
    private Instant now = Instant.parse(BASELINE).plusSeconds(10);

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
                method = sys.argv[sys.argv.index('--method') + 1]
                base = pathlib.Path(__file__).parent
                path = urllib.parse.urlsplit(sys.argv[-1]).path
                file = base / 'fixtures.json'
                fixtures = json.loads(file.read_text())
                if method == 'POST':
                    assert path in ['/repos/owner/repo/issues/7/comments', '/repos/owner/repo/issues/8/comments']
                    comment = 1001 + fixtures.get('__posted', 0)
                    fixtures['__posted'] = comment - 1000
                    body = json.load(sys.stdin)['body']
                    at = '2026-01-01T00:00:02Z'
                    obj = dict(id=comment, body=body, user=dict(id=99, type='User'), created_at=at, updated_at=at,
                               issue_url='https://api.github.com' + path.removesuffix('/comments'))
                    fixtures[path].append(obj)
                    ref = f'/repos/owner/repo/issues/comments/{comment}'
                    fixtures[ref] = obj
                    fixtures[ref + '/reactions'] = []
                    file.write_text(json.dumps(fixtures))
                    if fixtures.get('__lost_post'):
                        sys.exit(1)
                    print('HTTP/2 201 Created\\nContent-Type: application/json\\n')
                    print(json.dumps(obj))
                    sys.exit(0)
                assert method == 'GET'
                data = fixtures[path]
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
                directory = pathlib.Path(__file__).parent
                sidecar = os.environ.get('PI_BRIDGE_NATIVE_LEDGER')
                ledger = dict(version=1, attempt=os.environ.get('PI_BRIDGE_NATIVE_ATTEMPT'), requests=0,
                              completed=0, stop=None, providerFailure=None)
                if sidecar:
                    pathlib.Path(sidecar).write_text(json.dumps(ledger))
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
                        exiting = (directory / 'exit-after-prompt').exists()
                        failure = directory / 'provider-failure'
                        failed = arg('--provider') == 'openai-codex' and failure.exists()
                        reason = 'error' if failed else 'stop'
                        if sidecar and failed:
                            kind, at = failure.read_text().split(':')
                            ledger.update(requests=1, completed=1, providerFailure=kind, providerRetryAtMillis=int(at),
                                          providerAttemptKind='PRIMARY')
                            pathlib.Path(sidecar).write_text(json.dumps(ledger))
                        with file.open('a') as transcript:
                            user = dict(role='user', content=command['message'])
                            transcript.write(json.dumps(dict(type='message', message=user)) + '\\n')
                            if not exiting:
                                message = dict(role='assistant', stopReason=reason)
                                transcript.write(json.dumps(dict(type='message', message=message)) + '\\n')
                        with (pathlib.Path(__file__).parent / 'prompts').open('a') as log:
                            record = dict(prompt=command['message'], resumed=resumed, file=str(file), model=arg('--model'))
                            log.write(json.dumps(record) + '\\n')
                        send(**ack, data=dict(disposition='started'))
                        send(type='agent_start')
                        if exiting:
                            sys.exit(1)
                        assistant = dict(role='assistant', stopReason=reason, content=[], errorMessage='usage_limit_reached')
                        send(type='message_end', message=assistant)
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
        fixtures.putArray(ISSUE + "/reactions");
        body("Implement a synthetic change.");
    }

    @Test
    void requiresNumericAuthorizedHumanApproverAndExcludesBridge() throws Exception {
        long request = request();
        reactions(request, 999, 9);
        assertEquals(0, poll(), diagnostic);
        reactions(request, 99, 9);
        assertEquals(0, poll(), diagnostic);
        reactions(request, 42, 9);
        var actor = (ObjectNode) fixtures.path(commentPath(request) + "/reactions").path(0).path("user");
        actor.put("type", "Bot");
        assertEquals(0, poll(), diagnostic);
        assertTrue(prompts().isEmpty());
        assertFalse(hasTask());
        reactions(request, 43, 9);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
        var defaults = last().options();
        assertEquals(new NativePiRunner.Profile("fake", "fake-default", "low"), defaults.profile());
        assertTrue(defaults.review());
        assertEquals(BigDecimal.valueOf(5), defaults.budget());
    }

    @Test
    void directThumbNominatesAnOlderIssueButCannotApproveIt() throws Exception {
        ((ObjectNode) fixtures.path(ISSUE)).put("created_at", BASELINE);
        assertEquals(0, poll(), diagnostic);
        assertEquals(0, fixtures.path("__posted").intValue(0));
        var reaction = fixtures.putArray(ISSUE + "/reactions").addObject();
        reaction.put("id", 100).put("content", "+1").put("created_at", time(2));
        reaction.putObject("user").put("id", 42).put("type", "User");
        long request = request();
        assertFalse(hasTask());
        reactions(request, 43, 2);
        assertEquals(0, poll(), diagnostic);
        assertFalse(hasTask());
        reactions(request, 43, 3);
        assertEquals(0, poll(), diagnostic);
        assertEquals(request, last().comment());
    }

    @Test
    void validatesModelThinkingReviewAndBudgetWithoutSilentlyChangingThem() throws Exception {
        String invalid = "model: unconfigured\nTake action.";
        body(invalid);
        reactions(request(), 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertTrue(diagnostic.contains("Model alias not configured"), diagnostic);
        assertFalse(hasTask());
        String valid = "model: other\nthinking: high\nreview: no\nbudget: 2.5\nDo the work.\n```\nmodel: example\n```";
        body(valid);
        reactions(request(), 43, 4);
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
        assertEquals(1, poll(), diagnostic);
        assertFalse(hasTask());
    }

    @Test
    void editsNeedANewApprovalCommentAndOldThumbsNeverApply() throws Exception {
        long original = request();
        reactions(original, 43, 4);
        body("A deliberately changed body.");
        long updated = request();
        assertFalse(original == updated);
        assertTrue(prompts().isEmpty());
        reactions(updated, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertTrue(prompts().getFirst().path("prompt").stringValue().contains("A deliberately changed body."));
        var json = (ObjectNode) PiRpc.JSON.readTree(Files.readString(config));
        json.put("acceptNativeIssueExecution", false);
        Files.writeString(config, json.toString());
        assertEquals(2, poll(), diagnostic);
        assertTrue(diagnostic.contains("explicit local opt-in"));
    }

    @Test
    void forgedOrEditedApprovalCommentCannotLaunchPi() throws Exception {
        long request = request();
        var original = (ObjectNode) fixtures.path(commentPath(request));
        var forged = original.deepCopy();
        forged.putObject("user").put("id", 42).put("type", "User");
        fixtures.set(commentPath(request), forged);
        reactions(request, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertFalse(hasTask());
        var edited = original.deepCopy();
        edited.put("body", original.path("body").stringValue() + " Different text.");
        fixtures.set(commentPath(request), edited);
        assertEquals(0, poll(), diagnostic);
        assertFalse(hasTask());
    }

    @Test
    void lostPostResponseIsReconciledWithoutAnotherPost() throws Exception {
        fixtures.put("__lost_post", true);
        assertEquals(1, poll(), diagnostic);
        assertEquals(1, fixtures.path("__posted").intValue());
        reactions(1001, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, fixtures.path("__posted").intValue());
        assertEquals(1, prompts().size());
    }

    @Test
    void reapprovalAfterStagingUsesTheNewBodyOnly() throws Exception {
        long original = request();
        reactions(original, 43, 4);
        var initial = fixtures.path(commentPath(original));
        fixtures.putObject(commentPath(original)).put("afterReads", 2).set("value", initial);
        assertEquals(1, poll(), diagnostic);
        assertFalse(last().fenced());
        body("Replace the staged instructions.");
        long next = request();
        reactions(next, 43, 5);
        assertEquals(0, poll(), diagnostic);
        assertEquals(next, last().comment());
        assertEquals(1, prompts().size());
        assertTrue(prompts().getFirst().path("prompt").stringValue().contains("Replace the staged instructions."));
    }

    @Test
    void temporaryApiFailureAfterStagingDoesNotSendOrLoseTheApprovedEvent() throws Exception {
        long request = request();
        var initial = fixtures.path(commentPath(request));
        reactions(request, 43, 4);
        fixtures.putObject(commentPath(request)).put("afterReads", 2).set("value", initial);
        assertEquals(1, poll(), diagnostic);
        assertTrue(prompts().isEmpty());
        assertFalse(last().fenced());
        fixtures.set(commentPath(request), initial);
        assertEquals(0, poll(), diagnostic);
        assertTrue(last().fenced());
        assertEquals(1, prompts().size());
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
    }

    @Test
    void freshRevalidationRefusesRevocationAndLocalCommandCannotBypassIt() throws Exception {
        long request = request();
        var initial = fixtures.path(commentPath(request));
        reactions(request, 43, 4);
        fixtures.putObject(commentPath(request)).put("afterReads", 2).set("value", initial);
        assertEquals(1, poll(), diagnostic);
        fixtures.set(commentPath(request), initial);
        fixtures.putArray(commentPath(request) + "/reactions");
        assertEquals(0, poll(), diagnostic);
        assertTrue(prompts().isEmpty());
        var settings = IssueControlConfig.read(config).repositories().getFirst().coordinator();
        try (var coordinator = TaskCoordinator.open(root, settings, (repo, branch) -> null)) {
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> coordinator.run(7, null, false));
        }
    }

    @Test
    void revokedApprovalAfterPiStartedStillPreventsThePrompt() throws Exception {
        long request = request();
        reactions(request, 43, 4);
        String endpoint = commentPath(request) + "/reactions";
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
    void titleChangeDuringPiStartupInvalidatesTheThumb() throws Exception {
        long request = request();
        reactions(request, 43, 4);
        var prior = (ObjectNode) fixtures.path(ISSUE);
        var changed = prior.deepCopy().put("title", "Changed after approval");
        var scripted = fixtures.putObject(ISSUE).put("afterReads", 3);
        scripted.set("value", prior);
        scripted.set("then", changed);
        assertEquals(1, poll(), diagnostic);
        assertTrue(Files.exists(temp.resolve("pi-started")));
        assertTrue(diagnostic.contains("prompt fence"), diagnostic);
        assertFalse(last().fenced());
        assertTrue(prompts().isEmpty());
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

    @Test
    void quotaWaitSurvivesReopenAndKeepsUnrelatedProviderRunning() throws Exception {
        configureQuota();
        long first = request();
        reactions(first, 43, 4);
        var due = now.plusSeconds(150);
        Files.writeString(temp.resolve("provider-failure"), "QUOTA_EXHAUSTED:" + due.toEpochMilli());
        assertEquals(0, poll(), diagnostic);
        var wait = quota();
        assertEquals(NativeQuota.Reason.QUOTA_EXHAUSTED, wait.reason());
        assertEquals(due.toEpochMilli(), wait.due());
        assertEquals(TaskStore.State.WAITING_QUOTA, task(7).state());
        assertEquals(1, prompts().size());

        var listed = (tools.jackson.databind.node.ArrayNode) fixtures.path(REPO + "/issues");
        listed.addObject().put("number", 8);
        var other = fixtures.putObject(REPO + "/issues/8");
        other.put("id", 800).put("number", 8).put("state", "open").put("body", "Same account task.");
        other.put("title", "Independent").put("created_at", time(1)).putObject("user").put("id", 42).put("type", "User");
        fixtures.putArray(REPO + "/issues/8/comments");
        assertEquals(0, poll(), diagnostic);
        reactions(1002, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size()); // The same account is gated before launch.
        ((ObjectNode) fixtures.path(REPO + "/issues/8")).put("body", "model: other\nIndependent task.");
        assertEquals(0, poll(), diagnostic);
        reactions(1003, 43, 4);
        assertEquals(0, poll(), diagnostic);
        assertEquals(TaskStore.State.DONE, task(8).state());
        assertEquals(2, prompts().size());

        now = due.minusMillis(1);
        assertEquals(0, poll(), diagnostic);
        assertEquals(2, prompts().size());
        now = due;
        Files.delete(temp.resolve("provider-failure"));
        assertEquals(0, poll(), diagnostic);
        var runs = prompts();
        assertEquals(3, runs.size());
        var resumed = runs.getLast();
        assertEquals(runs.getFirst().path("file"), resumed.path("file"));
        assertEquals(runs.getFirst().path("model"), resumed.path("model"));
        assertTrue(resumed.path("resumed").booleanValue());
        assertTrue(resumed.path("prompt").stringValue().contains("Continue the existing task"));
        assertFalse(resumed.path("prompt").stringValue().contains("Implement a synthetic change."));
        assertEquals(TaskStore.State.DONE, task(7).state());
    }

    @Test
    void rateLimitBackoffGrowsAndStopsAtTheConfiguredAttemptCap() throws Exception {
        configureQuota();
        reactions(request(), 43, 4);
        Files.writeString(temp.resolve("provider-failure"), "RATE_LIMITED:0");
        assertEquals(0, poll(), diagnostic);
        var first = quota();
        assertEquals(0, first.retries());
        assertEquals(now.plusMillis(18_750).toEpochMilli(), first.due());
        now = Instant.ofEpochMilli(first.due());
        assertEquals(0, poll(), diagnostic);
        var second = quota();
        assertEquals(1, second.retries());
        assertEquals(now.plusMillis(37_500).toEpochMilli(), second.due());
        now = Instant.ofEpochMilli(second.due());
        assertEquals(0, poll(), diagnostic);
        assertEquals(2, quota().retries());
        assertEquals(TaskStore.State.FAILED, task(7).state());
        now = now.plusSeconds(3600);
        assertEquals(0, poll(), diagnostic);
        assertEquals(3, prompts().size());
    }

    @Test
    void assistantTextAndPermanentProviderFailureNeverScheduleRetries() throws Exception {
        configureQuota();
        reactions(request(), 43, 4);
        Files.writeString(temp.resolve("provider-failure"), "AUTH_OR_ENTITLEMENT:0");
        assertEquals(0, poll(), diagnostic);
        assertEquals(TaskStore.State.FAILED, task(7).state());
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            assertEquals(0, store.quotaUntil("a".repeat(64)));
        }
        now = now.plusSeconds(3600);
        assertEquals(0, poll(), diagnostic);
        assertEquals(1, prompts().size());
    }

    @Test
    void revokedApprovalAtDueTimeDoesNotLaunchAQuotaContinuation() throws Exception {
        configureQuota();
        long request = request();
        reactions(request, 43, 4);
        Files.writeString(temp.resolve("provider-failure"), "TEMPORARY_PROVIDER:0");
        assertEquals(0, poll(), diagnostic);
        now = Instant.ofEpochMilli(quota().due());
        fixtures.putArray(commentPath(request) + "/reactions");
        assertEquals(0, poll(), diagnostic);
        assertTrue(diagnostic.contains("approval changed"), diagnostic);
        assertEquals(TaskStore.State.WAITING_QUOTA, task(7).state());
        assertEquals(1, prompts().size());
    }

    @Test
    void changedAccountPolicyDoesNotSpendAQueuedContinuation() throws Exception {
        configureQuota();
        reactions(request(), 43, 4);
        Files.writeString(temp.resolve("provider-failure"), "QUOTA_EXHAUSTED:0");
        assertEquals(0, poll(), diagnostic);
        now = Instant.ofEpochMilli(quota().due());
        var json = (ObjectNode) PiRpc.JSON.readTree(Files.readString(config));
        var changed = (ObjectNode) json.path("repositories").path(0).path("quota");
        changed.put("accountSha256", "b".repeat(64));
        Files.writeString(config, json.toString());
        assertEquals(0, poll(), diagnostic);
        assertTrue(diagnostic.contains("account or policy changed"), diagnostic);
        assertEquals(0, quota().retries());
        assertEquals(1, prompts().size());
    }

    @Test
    void rolledBackTranscriptCannotPassTheNewerQuotaCheckpoint() throws Exception {
        configureQuota();
        reactions(request(), 43, 4);
        Files.writeString(temp.resolve("provider-failure"), "RATE_LIMITED:0");
        assertEquals(0, poll(), diagnostic);
        var session = Path.of(prompts().getFirst().path("file").stringValue());
        byte[] old = Files.readAllBytes(session);
        now = Instant.ofEpochMilli(quota().due());
        assertEquals(0, poll(), diagnostic);
        assertEquals(2, prompts().size());
        Files.write(session, old); // Intact, also ends with an assistant error, but from an older turn.
        now = Instant.ofEpochMilli(quota().due());
        assertEquals(0, poll(), diagnostic);
        assertEquals(2, prompts().size());
        assertEquals(TaskStore.State.RECOVERY_REQUIRED, task(7).state());
    }

    @Test
    void adoptingAnExistingPrDoesNotClearThePreviousAccountCooldown() throws Exception {
        configureQuota();
        reactions(request(), 43, 4);
        Files.writeString(temp.resolve("provider-failure"), "RATE_LIMITED:0");
        assertEquals(0, poll(), diagnostic);
        long due = quota().due();
        var json = (ObjectNode) PiRpc.JSON.readTree(Files.readString(config));
        var settings = (ObjectNode) json.path("repositories").path(0).path("quota");
        settings.put("accountSha256", "b".repeat(64));
        Files.writeString(config, json.toString());
        var pr = fixtures.putArray(REPO + "/pulls").addObject().put("number", 19).put("state", "open");
        pr.putObject("head").put("ref", "pi-bridge/issue-7").putObject("repo").put("id", 123);
        pr.putObject("base").put("ref", "main").putObject("repo").put("id", 123);
        assertEquals(0, poll(), diagnostic);
        assertEquals(19L, task(7).prNumber());
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            assertEquals(due, store.quotaUntil("a".repeat(64)));
        }
        assertEquals(1, prompts().size());
    }

    private void configureQuota() throws IOException {
        var runtime = Files.writeString(temp.resolve("synthetic-preload.mjs"), "// verified by the fake Pi process only\n");
        var json = (ObjectNode) PiRpc.JSON.readTree(Files.readString(config));
        var entry = (ObjectNode) json.path("repositories").path(0);
        ((ObjectNode) entry.path("models").path("normal")).put("provider", "openai-codex");
        var quota = entry.putObject("quota").put("runtime", runtime.toString()).put("accountSha256", "a".repeat(64));
        quota.put("initialSeconds", 15).put("maxSeconds", 60).put("maxRetries", 2);
        Files.writeString(config, json.toString());
    }

    private TaskStore.Task task(int issue) throws Exception {
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            return store.find("owner/repo", issue).orElseThrow();
        }
    }

    private NativeQuota.Wait quota() throws Exception {
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            var task = store.find("owner/repo", 7).orElseThrow();
            return java.util.Objects.requireNonNull(store.quota(task.id()));
        }
    }

    private void acceptInitial() throws Exception {
        reactions(request(), 43, 4);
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
            var clock = Clock.fixed(now, ZoneOffset.UTC);
            var env = Map.of("PI_BRIDGE_GH", gh.toString());
            result = IssueControlCli.run(args.toArray(String[]::new), env, err, clock, () -> 0.5);
        }
        fixtures = (ObjectNode) PiRpc.JSON.readTree(Files.readString(temp.resolve("fixtures.json")));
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
        var issue = fixtures.putObject(ISSUE).put("id", 700).put("number", 7).put("state", "open").put("body", value);
        issue.put("title", "Test issue").put("created_at", time(1));
        issue.putObject("user").put("id", 42).put("type", "User");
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

    private long request() throws Exception {
        assertEquals(0, poll(), diagnostic);
        try (var store = new TaskStore(root.resolve("tasks.sqlite"))) {
            var request = java.util.Objects.requireNonNull(store.approvalRequest(7));
            return java.util.Objects.requireNonNull(request.comment());
        }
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
