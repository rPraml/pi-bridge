package dev.praml.pibridge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativePiRunnerTest {
    private static final NativePiRunner.Profile PROFILE = new NativePiRunner.Profile("test", "model", "high");
    @TempDir
    Path temp;
    private Path checkout;
    private Path sessions;
    private NativePiRunner runner;

    @BeforeEach
    void setup() throws Exception {
        checkout = Files.createDirectory(temp.resolve("checkout"));
        var privateDirectory = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        sessions = Files.createDirectory(temp.resolve("sessions"), privateDirectory);
        var pi = Files.writeString(temp.resolve("pi"), """
                #!/usr/bin/python3
                import json, os, pathlib, sys
                args = sys.argv[1:]
                def arg(name):
                    return args[args.index(name) + 1]
                def send(**data):
                    print(json.dumps(data), flush=True)
                assert arg('--mode') == 'rpc'
                assert '--no-mcp' in args and '--no-extensions' in args
                if '--session' in args:
                    file = pathlib.Path(arg('--session'))
                    id = json.loads(file.read_text().splitlines()[0])['id']
                else:
                    id = arg('--session-id')
                    file = pathlib.Path(arg('--session-dir')) / 'session.jsonl'
                flags = pathlib.Path('flags')
                behavior = flags.read_text() if flags.exists() else ''
                retry_disabled = False
                for line in sys.stdin:
                    command = json.loads(line)
                    kind = command['type']
                    response = dict(id=command['id'], type='response', command=kind, success=True)
                    if kind == 'get_state':
                        send(**response, data=dict(sessionId=id, sessionFile=str(file), isStreaming=False,
                             isCompacting=False, pendingMessageCount=0, thinkingLevel=arg('--thinking'),
                             model=dict(provider=arg('--provider'), id='wrong' if behavior == 'wrong' else arg('--model'))))
                    elif kind == 'set_auto_retry':
                        assert command['enabled'] is False
                        retry_disabled = True
                        send(**response)
                    elif kind == 'prompt':
                        assert retry_disabled and command['message'].startswith('Task instructions:')
                        pathlib.Path('prompted').touch()
                        send(**response, data={'disposition': 'started'})
                        send(type='agent_start')
                        answer = 'review' if '--no-tools' in args else ('resumed' if file.exists() else 'started')
                        if not file.exists():
                            file.write_text(json.dumps(dict(type='session', id=id, cwd=os.getcwd())) + '\\n')
                        send(type='message_end', message=dict(role='assistant',
                             stopReason='error' if behavior == 'provider-error' else 'stop',
                             content=[dict(type='text', text=answer)]))
                        send(type='agent_end')
                        send(type='agent_settled', aborted=False)
                    elif kind == 'get_session_stats':
                        send(**response, data=dict(sessionId=id, sessionFile=str(file), tokens={'total':42}, cost=0.1))
                    else:
                        raise AssertionError(kind)
                """);
        Files.setPosixFilePermissions(pi, PosixFilePermissions.fromString("rwx------"));
        runner = new NativePiRunner(pi, Files.createDirectory(temp.resolve("agent")), sessions, Duration.ofSeconds(15));
    }

    @Test
    void reopensExactPersistentSessionAndKeepsReviewSeparate() throws Exception {
        UUID id = UUID.randomUUID();
        var first = runner.run(checkout, id, null, PROFILE, NativePiRunner.Mode.CODING, "first");
        assertEquals(NativePiRunner.Outcome.COMPLETED, first.outcome());
        assertEquals(List.of("started"), first.text());
        assertNotNull(first.session());
        assertNotNull(first.usage());
        assertEquals(42, first.usage().path("total").intValue());
        assertEquals(0.1, first.usage().path("estimatedUsd").doubleValue());
        assertThrows(java.io.IOException.class, () -> runner.run(checkout, id, null, PROFILE, NativePiRunner.Mode.CODING, "again"));
        var next = runner.run(checkout, id, first.session(), PROFILE, NativePiRunner.Mode.CODING, "continue");
        assertEquals(first.session(), next.session());
        assertEquals(List.of("resumed"), next.text());
        var review = runner.run(checkout, UUID.randomUUID(), null, PROFILE, NativePiRunner.Mode.REVIEW, "diff and report");
        assertEquals(List.of("review"), review.text());
        assertFalse(first.session().equals(review.session()));
    }

    @Test
    void refusesWrongModelBeforeSendingPrompt() throws Exception {
        Files.writeString(checkout.resolve("flags"), "wrong");
        var id = UUID.randomUUID();
        var failure = assertThrows(RpcFailure.class, () -> runner.run(checkout, id, null, PROFILE, NativePiRunner.Mode.CODING, "x"));
        assertEquals(RpcFailure.Kind.PROTOCOL, failure.kind);
        assertFalse(Files.exists(checkout.resolve("prompted")));
    }

    @Test
    void refusesMissingForeignAndSymlinkSessions() throws Exception {
        var id = UUID.randomUUID();
        var slot = Files.createDirectory(sessions.resolve("coding-" + id));
        var file = slot.resolve("session.jsonl");
        assertThrows(java.io.IOException.class, () -> runner.run(checkout, id, file, PROFILE, NativePiRunner.Mode.CODING, "x"));
        var foreign = Files.writeString(temp.resolve("foreign"), "not a session");
        Files.createSymbolicLink(file, foreign);
        assertThrows(java.io.IOException.class, () -> runner.run(checkout, id, file, PROFILE, NativePiRunner.Mode.CODING, "x"));
        assertTrue(Files.exists(foreign));
        Files.delete(file);
        Files.writeString(file, """
                {"type":"session","id":"other","cwd":"/tmp"}
                """);
        assertThrows(java.io.IOException.class, () -> runner.run(checkout, id, file, PROFILE, NativePiRunner.Mode.CODING, "x"));
        assertFalse(Files.exists(checkout.resolve("prompted")));
    }

    @Test
    void genericProviderFailureIsNotClassifiedAsQuota() throws Exception {
        Files.writeString(checkout.resolve("flags"), "provider-error");
        var result = runner.run(checkout, UUID.randomUUID(), null, PROFILE, NativePiRunner.Mode.CODING, "fail");
        assertEquals(NativePiRunner.Outcome.ASSISTANT_FAILED, result.outcome());
        assertTrue(result.text().isEmpty());
    }
}
