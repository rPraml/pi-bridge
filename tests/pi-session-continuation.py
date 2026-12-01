#!/usr/bin/env python3
"""Exercise the saved-session boundary of Pi 1.7.0 against loopback only."""
import http.server
import json
import os
from pathlib import Path
import selectors
import shutil
import subprocess
import tempfile
import threading
import uuid

ORIGINAL = 'Synthetic assignment, run the first fixture action.'
CONTINUE = 'Continue the same assignment from the saved checkpoint. Do not repeat completed actions.'


def run(root, pi):
    seen = []

    class Provider(http.server.BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            seen.append(body['messages'])
            turn = len(seen)
            if turn in (2, 3):
                payload = json.dumps({'error': {'type': 'usage_limit_reached', 'message': 'fixture exhausted'}}).encode()
                self.send_response(429)
                self.send_header('Content-Type', 'application/json')
            else:
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream')
                if turn in (1, 4):
                    marker = 'first' if turn == 1 else 'second'
                    command = f"printf '{marker}\\n' >> effects"
                    delta = {'role': 'assistant', 'tool_calls': [{'index': 0, 'id': f'call_{marker}',
                             'type': 'function', 'function': {'name': 'bash', 'arguments': json.dumps({'command': command})}}]}
                    reason = 'tool_calls'
                else:
                    assert turn == 5
                    delta, reason = {'role': 'assistant', 'content': 'Fixture complete.'}, 'stop'
                chunk = {'id': 'fixture', 'object': 'chat.completion.chunk', 'created': 0, 'model': 'fixture',
                         'choices': [{'index': 0, 'delta': delta, 'finish_reason': reason}]}
                payload = f'data: {json.dumps(chunk)}\n\ndata: [DONE]\n\n'.encode()
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Provider) as provider:
        thread = threading.Thread(target=provider.serve_forever, daemon=True)
        thread.start()
        try:
            agent, workspace, sessions = [root / name for name in ('agent', 'workspace', 'sessions')]
            for path in (agent, workspace, sessions):
                path.mkdir(mode=0o700)
            (agent / 'models.json').write_text(json.dumps({'providers': {'fixture': {
                'baseUrl': f'http://127.0.0.1:{provider.server_port}/v1', 'api': 'openai-completions',
                'apiKey': 'fixture-not-a-secret', 'models': [{'id': 'fixture'}]}}}))
            session_id = str(uuid.uuid4())
            session_file = None
            env = {'HOME': str(root), 'PATH': os.environ['PATH'], 'PI_OFFLINE': '1'}
            for attempt, (prompt, reason, calls) in enumerate(((ORIGINAL, 'error', 2),
                    (CONTINUE, 'error', 3), (CONTINUE, 'stop', 5))):
                session_flags = ['--session-id', session_id] if attempt == 0 else ['--session', session_file]
                argv = [pi, '--mode', 'rpc', '--offline', '--no-extensions', '--no-mcp', '--no-skills',
                        '--no-prompt-templates', '--no-context-files', '--no-themes', '--agent-dir', str(agent),
                        '--session-dir', str(sessions), '--model', 'fixture/fixture', '--thinking', 'off',
                        '--tools', 'bash', *session_flags]
                with subprocess.Popen(argv, cwd=workspace, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE, bufsize=0) as child, selectors.DefaultSelector() as selector:
                    selector.register(child.stdout, selectors.EVENT_READ)

                    def send(kind, **fields):
                        child.stdin.write((json.dumps({'id': kind, 'type': kind, **fields}) + '\n').encode())

                    def events():
                        while selector.select(10):
                            line = child.stdout.readline()
                            assert line, child.stderr.read().decode()
                            yield json.loads(line)
                        raise AssertionError('RPC timed out')

                    stream = events()

                    def response(kind):
                        result = next(event for event in stream if event.get('id') == kind)
                        assert result['success'], result
                        return result.get('data')

                    try:
                        send('set_auto_retry', enabled=False)
                        response('set_auto_retry')
                        send('get_state')
                        state = response('get_state')
                        assert len(seen) == (0, 2, 3)[attempt], 'Reopening started a model call'
                        assert not state['isStreaming'] and not state['isCompacting'] and not state['pendingMessageCount']
                        assert state['sessionId'] == session_id and state['thinkingLevel'] == 'off'
                        assert state['model']['provider'] == state['model']['id'] == 'fixture'
                        if session_file is not None:
                            assert state['sessionFile'] == session_file
                        session_file = state['sessionFile']
                        # One send per explicitly admitted process; reopening alone cannot run it.
                        send('prompt', message=prompt)
                        last_reason = None
                        for event in stream:
                            if event['type'] == 'message_end' and event['message']['role'] == 'assistant':
                                last_reason = event['message']['stopReason']
                            if event['type'] == 'agent_settled':
                                break
                        assert last_reason == reason and len(seen) == calls, (last_reason, len(seen))
                        child.stdin.close()
                        assert child.wait(timeout=10) == 0, child.stderr.read().decode()
                    finally:
                        if child.poll() is None:
                            child.kill()
                lines = [json.loads(line) for line in Path(session_file).read_bytes().splitlines()]
                assert lines[0]['id'] == session_id and lines[0]['cwd'] == str(workspace)
                messages = [line['message'] for line in lines if line['type'] == 'message']
                assert [m['role'] for m in messages].count('toolResult') == (1, 1, 2)[attempt]
                assert (workspace / 'effects').read_text() == ('first\nsecond\n' if attempt == 2 else 'first\n')
            for context in seen[2:]:
                wire = json.dumps(context)
                assert wire.count(ORIGINAL) == 1 and CONTINUE in wire and 'call_first' in wire
        finally:
            provider.shutdown()
            thread.join()


if __name__ == '__main__':
    executable = shutil.which('pi')
    assert executable and subprocess.check_output([executable, '--version'], text=True).strip() == '1.7.0'
    with tempfile.TemporaryDirectory(prefix='pibridge-session-') as tmp:
        run(Path(tmp), executable)
    print('Pi 1.7.0 saved-session continuation: passed (loopback only)')
