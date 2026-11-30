#!/usr/bin/env python3
"""Run the actual Linux Native Image CLI with synthetic Pi and mocked gh API routes."""

from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
import time
from urllib.parse import urlsplit


REPO = "/repos/fixture/demo"
ISSUE = "/issues/comments"
ROOT = Path(__file__).resolve().parent
ALICE = {"id": 12, "login": "alice", "type": "User"}
OBSERVER = {"id": 88, "login": "observer", "type": "User"}
OTHER = {"id": 13, "login": "other", "type": "User"}
THREAD = {"number": 7, "state": "open", "body": "must not be a prompt"}
PI = '''#!/usr/bin/python3
import json, os, sys
from pathlib import Path
assert "--no-tools" in sys.argv and "--no-extensions" in sys.argv
assert not {"GH_TOKEN", "GITHUB_TOKEN", "GH_CONFIG_DIR", "PI_BRIDGE_GH", "SSH_AUTH_SOCK"} & os.environ.keys()
assert not (Path.home() / ".config/gh/hosts.yml").exists()
request = json.loads(sys.stdin.readline())
def emit(value):
    print(json.dumps(value), flush=True)
response = {"type": "response", "id": request["id"], "command": request["type"], "success": True}
if request["type"] == "get_state":
    emit(dict(response, data={"isStreaming": False}))
else:
    assert request["type"] == "prompt"
    emit(dict(response, data={"disposition": "started"}))
    emit({"type": "message_end", "message": {"role": "assistant", "stopReason": "stop",
          "content": [{"type": "text", "text": request["message"]}]}})
    emit({"type": "agent_settled", "aborted": False})
assert sys.stdin.read() == ""
'''


def timestamp(offset):
    return (datetime.now(timezone.utc) + timedelta(seconds=offset)).isoformat(timespec="seconds")


def comment(number, user, text, at):
    return {"id": number, "user": user, "body": text, "created_at": at, "updated_at": at,
            "issue_url": "https://api.github.com" + REPO + "/issues/7"}


class Routes(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, body, status=200):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        path = urlsplit(self.path).path
        if path not in self.server.routes:
            self.reply({"message": "unexpected synthetic route"}, 404)
        else:
            self.reply(self.server.routes[path])

    def do_POST(self):
        assert self.path.startswith("/repositories/50/issues/comments/") and self.path.endswith("/reactions")
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.posts.append((self.path, body["content"]))
        self.reply({}, 201)


def smoke(binary, work, server):
    fake = work / "fake-gh.py"
    shutil.copyfile(ROOT / fake.name, fake)
    fake.chmod(0o700)
    fake.with_suffix(".url").write_text(f"http://127.0.0.1:{server.server_port}", encoding="utf-8")
    pi = work / "pi-fixture"
    pi.write_text(PI, encoding="utf-8")
    pi.chmod(0o700)
    env = dict(os.environ, PI_BRIDGE_GH=str(fake), GH_TOKEN="synthetic", GH_HOST="invalid.example",
               GH_CONFIG_DIR=str(work / "not-accessed"), SSH_AUTH_SOCK=str(work / "not-an-agent"))
    env.pop("PI_BRIDGE_AGENT_DIR", None)

    def cli(*args, expected=0, prompt=None):
        result = subprocess.run([binary, *args], env=env, input=prompt, text=True, capture_output=True, timeout=40)
        assert result.returncode == expected, (args, result.returncode, result.stderr)
        return json.loads(result.stdout) if result.stdout else None

    assert cli("state", pi, "5") == {"isStreaming": False}
    result = cli("prompt", pi, "5", prompt="native fixture")
    assert result["text"] == ["native fixture"]
    local = work / "local"
    submitted = cli("submit", local, "idempotent", prompt="queued native fixture")
    assert cli("submit", local, "idempotent", prompt="queued native fixture") == submitted
    task = submitted["id"]
    assert cli("list", local) == [submitted]
    assert cli("status", local, task)["audit"][0]["reason"] == "SUBMITTED"
    worker = subprocess.Popen([binary, "worker", "run", local, pi, "5"], env=env, stderr=subprocess.PIPE, text=True)
    try:
        until = time.monotonic() + 15
        while time.monotonic() < until:
            status = cli("status", local, task)
            if status["task"]["state"] == "SUCCEEDED":
                assert status["result"]["text"] == ["queued native fixture"]
                break
            assert worker.poll() is None
            time.sleep(.1)
        else:
            raise AssertionError("native worker failed to settle queue task")
    finally:
        if worker.poll() is None:
            worker.terminate()
        _, err = worker.communicate(timeout=10)
        assert worker.returncode in (130, -15, 143), err

    config = work / "intake.yaml"
    queue = work / "github"
    config.write_text('github:\n  "Mixed name":\n    repositories: [Fixture/Demo]\n'
                      '    authorization: {users: [alice, observer]}\n    debounce: 0s\n', encoding="utf-8")
    routes = server.routes
    historical = comment(1, ALICE, "historical", timestamp(-60))
    routes.update({"/user": OBSERVER, "/users/alice": ALICE, "/users/observer": OBSERVER,
                   REPO: {"id": 50, "full_name": "fixture/demo"}, REPO + "/issues": [THREAD],
                   REPO + "/issues/7": THREAD, REPO + ISSUE: [historical],
                   REPO + "/issues/7/comments": [historical], REPO + ISSUE + "/1/reactions": []})
    cli("github", "poll", config, queue, "--once")
    assert cli("list", queue) == [] and not server.posts
    cli("github", "preview", config, queue, "fixture/demo", "7", expected=1)

    approved = comment(2, ALICE, "approved exact text", timestamp(30))
    rejected = comment(3, OTHER, "unapproved text", timestamp(31))
    own = comment(4, OBSERVER, "observer output", timestamp(32))
    listing = [historical, approved, rejected, own]
    routes.update({REPO + ISSUE: listing, REPO + "/issues/7/comments": listing, REPO + ISSUE + "/2": approved,
                   REPO + ISSUE + "/3/reactions": [{"id": 111, "content": "+1", "user": OBSERVER,
                                                     "created_at": timestamp(35)}]})
    cli("github", "poll", config, queue, "--once")
    assert server.posts == [("/repositories/50/issues/comments/2/reactions", "eyes")]
    review = cli("github", "preview", config, queue, "fixture/demo", "7")
    batch = json.loads(review["prompt"])
    assert [item["text"] for item in batch["approvedComments"]] == ["approved exact text"]
    assert len(review["digest"]) == 64
    cli("github", "run", config, queue, "fixture/demo", "7", review["digest"], pi, expected=1)
    assert cli("list", queue) == []
    with sqlite3.connect(queue / "queue.sqlite") as db:
        assert db.execute("SELECT source, pending, actor, task FROM github_revision").fetchall() == [(2, 1, 12, None)]
    invalid = work / "invalid.yaml"
    invalid.write_text(config.read_text(encoding="utf-8").replace("debounce: 0s", "poll-interval: 0s"), encoding="utf-8")
    cli("github", "poll", invalid, queue, "--once", expected=2)


def main():
    binary = Path(sys.argv[1] if len(sys.argv) > 1 else "target/pi-bridge").resolve(strict=True)
    with binary.open("rb") as artifact:
        assert artifact.read(4) == b"\x7fELF", "not an executable Native Image ELF"
    with TemporaryDirectory(prefix="pi-bridge-native-test-") as temp, ThreadingHTTPServer(("127.0.0.1", 0), Routes) as server:
        server.routes = {}
        server.posts = []
        service = Thread(target=server.serve_forever, daemon=True)
        service.start()
        try:
            smoke(binary, Path(temp), server)
        finally:
            server.shutdown()
    print("Native smoke passed: Pi subprocess, SQLite queue and GitHub YAML/polling against mock endpoints")


if __name__ == "__main__":
    main()
