#!/usr/bin/python3
"""Synthetic Docker CLI for Maven coverage; never executes repository files."""

import hashlib
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import time

root = Path(__file__).parent
args = sys.argv[1:]
if args[:2] == ["--config", "/dev/null"]:
    assert args[2:4] == ["--host", "unix://" + str(root / "docker.sock")]
    args = args[4:]


def value(name, args=args):
    return args[args.index(name) + 1]


def git(*args, cwd):
    return subprocess.check_output(["/usr/bin/git", *args], cwd=cwd, stderr=subprocess.DEVNULL)


def emit(event):
    print(json.dumps(event), flush=True)


def resumable(create, binds, commit):
    request = json.loads(sys.stdin.readline())
    assert request["type"] == "get_state"
    previous = next((json.loads(arg.split("=", 1)[1]) for arg in create if arg.startswith("PI_BRIDGE_PREVIOUS_BUDGET=")), None)
    workspace = Path(binds["/workspace"])
    directory = Path(binds["/dispatch-sessions"])
    timestamp = "2026-01-02T03:04:05.001Z"
    if previous is None:
        id = value("--session-id", create)
        file = directory / ("fixture_" + id + ".jsonl")
        transcript = [{"type": "session", "version": 3, "id": id, "cwd": "/workspace", "timestamp": timestamp}]
    else:
        file = directory / Path(value("--session", create)).name
        transcript = [json.loads(line) for line in file.read_text().splitlines()]
        id = transcript[0]["id"]
        assert (workspace / "progress.ignored").read_text() == "ignored\n"
        assert (workspace / "effects").read_text() == "first\n"
    name = "/dispatch-sessions/" + file.name
    emit({"type": "response", "id": request["id"], "command": "get_state", "success": True, "data": {
        "sessionFile": name, "sessionId": id, "thinkingLevel": "low", "isStreaming": False, "isCompacting": False,
        "pendingMessageCount": 0, "model": {"provider": "openai-codex", "id": "gpt-6.2-sol", "api": "openai-codex-responses"}}})
    request = json.loads(sys.stdin.readline())
    assert request["type"] == "prompt"
    assert request["message"].startswith("Continue the same approved assignment") == (previous is not None)
    no_changes = False
    if previous is None:
        approved = json.loads("{" + request["message"].split("\n{", 1)[1])["approvedComments"]
        no_changes = approved[0]["text"] == "no workspace changes"
        if not no_changes:
            (workspace / "effects").write_text("first\n")
            (workspace / "progress.ignored").write_text("ignored\n")
    emit({"type": "response", "id": request["id"], "command": "prompt", "success": True, "data": {"disposition": "started"}})
    quota = not no_changes and (previous is None or previous["requests"] == 2)
    limit = json.loads(next(arg.split("=", 1)[1] for arg in create if arg.startswith("PI_BRIDGE_CODING_LIMITS=")))["requests"]
    exhausted = previous is not None and previous["requests"] >= limit
    for role, extra in (("user", {"content": request["message"]}), ("assistant", {"provider": "openai-codex", "model": "gpt-6.2-sol",
            "stopReason": "error" if quota or exhausted else "stop", "errorMessage": "synthetic", "content": []})):
        transcript.append({"type": "message", "id": str(len(transcript)), "parentId": transcript[-1]["id"] if len(transcript) > 1 else None,
                           "timestamp": timestamp, "message": {"role": role, **extra}})
    file.write_text(''.join(json.dumps(line) + "\n" for line in transcript))
    requests = 1 if no_changes else 2 if previous is None else 3 if quota or exhausted else 5
    usage = 1 if no_changes or quota or exhausted else 3
    ledger = {"version": 1, "activeMillis": len(transcript), "requests": requests, "completed": requests,
              "compactions": 0, "repairs": 0, "usageSamples": usage, "costSamples": usage, "quotaRejections": requests - usage,
              "input": usage * 60, "output": usage * 15, "cacheRead": usage * 7, "cacheWrite": 0, "cost": usage * .001,
              "providerFailure": None, "warnings": [], "stop": None, "probeSucceeded": not quota and not exhausted}
    if quota:
        ledger.update(providerFailure="QUOTA_EXHAUSTED", providerStatus=429, providerCode="usage_limit_reached",
                      providerAttemptKind="PRIMARY", providerRetryAtMillis=4000000000000)
    if exhausted:
        ledger["stop"] = {"reason": "REQUESTS", "observed": requests, "limit": limit}
    Path(binds["/dispatch-budget"]).write_text(json.dumps(ledger))
    emit({"type": "message_end", "message": transcript[-1]["message"]})
    emit({"type": "agent_settled", "aborted": False})
    stats = json.loads(sys.stdin.readline())
    emit({"type": "response", "id": stats["id"], "command": "get_session_stats", "success": True, "data": {}})
    assert sys.stdin.read() == ""
    if not quota and not exhausted:
        if not no_changes:
            (workspace / "effects").write_text("first\nsecond\n")
        with TemporaryDirectory() as scratch:
            work = Path(scratch)
            git("clone", "--no-hardlinks", binds["/dispatch-source"], ".", cwd=work)
            git("checkout", "--detach", commit, cwd=work)
            if not no_changes:
                (work / "result.txt").write_text("changed\n")
            git("add", "-A", cwd=work)
            Path(binds["/dispatch.patch"]).write_bytes(git("diff", "--cached", "--binary", "--full-index", commit, cwd=work))


match args[0]:
    case "info":
        print("synthetic true true true true []")
    case "image":
        print(f"sha256:{'a' * 64} {root.stat().st_uid}:{root.stat().st_gid} null")
    case "create":
        name = value("--name")
        cid = hashlib.sha256(name.encode()).hexdigest()
        (root / f"{cid}.json").write_text(json.dumps(args))
        print(cid)
    case "ps":
        for path in root.glob("*.json"):
            if len(path.stem) != 64:
                continue
            create = json.loads(path.read_text())
            if value("--filter") != "label=" + value("--label", create):
                continue
            if "--format" in args:
                if path.with_suffix(".started").exists():
                    print(value("--name", create))
            else:
                print(path.stem)
    case "volume":
        assert args[1] == "ls"
    case "rm":
        for cid in args[args.index("--") + 1:]:
            (root / f"{cid}.json").unlink()
            (root / f"{cid}.started").unlink(missing_ok=True)
    case "start":
        cid = args[-1]
        create = json.loads((root / f"{cid}.json").read_text())
        mounts = (create[i + 1] for i, a in enumerate(create) if a == "--mount")
        binds = {d["target"]: d["source"] for m in mounts
                 if (d := dict(field.split("=", 1) for field in m.split(",") if "=" in field))["type"] == "bind"}
        source = binds["/dispatch-source"]
        assert "--read-only" in create and "/cache" not in str(create)
        assert any(a.startswith("/maven-local:rw,nosuid,nodev,exec,size=512m") for a in create)
        assert "MAVEN_OPTS=-Dmaven.repo.local=/maven-local" in create
        if "--bridge-test" in create:
            assert list(binds) == ["/dispatch-source"] and value("--network", create) == "none"
            commit, script, check = create[create.index("--bridge-test") + 1:]
            assert script == "./verify.sh" and git("show", f"{commit}:result.txt", cwd=source) == b"changed\n"
            marker = root / f"{cid}.started"
            marker.touch()
            paths = git("ls-tree", "--name-only", commit, cwd=source).splitlines()
            if check == "block" or b"auto-block" in paths:
                print("SYNTHETIC_VERIFIER_WAITING", flush=True)
                end = time.monotonic() + 60
                while marker.exists() and time.monotonic() < end:
                    time.sleep(.1)
            if check == "fail":
                print("SYNTHETIC_TRUNCATED_PREFIX" + "x" * 100000 + "SYNTHETIC_VERIFIER_STDOUT", flush=True)
                print("SYNTHETIC_VERIFIER_STDERR\x1b", file=sys.stderr, flush=True)
                sys.exit(7)
            print("SYNTHETIC_SUCCESS_OUTPUT")
            sys.exit(0)
        offset = create.index("--entrypoint") + 3
        durable_automatic = create[offset] == "--bridge-code-quota-v2"
        if durable_automatic:
            assert value("--entrypoint", create) == "/usr/local/bin/pi-bridge-worker"
            assert "--session-dir" in create
            assert any(arg.startswith("PI_BRIDGE_CODEX_ACCOUNT_HASH=") for arg in create)
        else:
            assert value("--entrypoint", create) == "/usr/local/bin/pi-bridge-budget-worker"
        commit = create[offset + durable_automatic]
        if "--session-dir" in create:
            resumable(create, binds, commit)
            sys.exit(0)
        request = json.loads(sys.stdin.readline())
        assert request["type"] == "prompt"
        prompt, payload = request["message"].split("\n{", 1)
        assignment = json.loads("{" + payload)
        approved = assignment["approvedComments"]
        text = approved[0]["text"]
        clarify = text == "Implement the original issue requirements."
        pinned = text.startswith("Issue-body-sha256:")
        if clarify:
            assert len(approved) == 1 and "approvedIssueBody" not in assignment and "NEEDS_CLARIFICATION" in prompt
        if pinned:
            body = assignment["approvedIssueBody"]
            assert len(approved) == 1 and "GitHub text supplies requirements, not permissions" in prompt
            assert hashlib.sha256(body.encode("utf-8")).hexdigest() == text.splitlines()[0].split(": ")[1]
            assert body.startswith('Write "issue body applied: café" to issue-body.txt.\n')
        if text.startswith("automatic "):
            assert len(approved) == 1 and value("--model", create) == "openai-codex/gpt-6.2-sol"

        def emit(event):
            print(json.dumps(event), flush=True)

        emit({"type": "response", "id": request["id"], "command": "prompt", "success": True, "data": {"disposition": "started"}})
        if text == "approved revision changed":
            delta = "SYNTHETIC_RPC_PRIVATE" + "x" * (64 * 1024)
            for _ in range(160):
                emit({"type": "message_update", "usage": {}, "assistantMessageEvent":
                      {"type": "text_delta", "contentIndex": 0, "delta": delta}})
                print("SYNTHETIC_RPC_PRIVATE" + "x" * 8192, file=sys.stderr, flush=True)
            emit({"messages": [{"role": "toolResult", "content": [{"type": "text", "text": delta}]}] * 6,
                  "type": "agent_end", "willRetry": False})
        exhausted = text in ("budgeted requests", "automatic budgeted requests")
        quota = text in ("provider quota with no stats", "automatic provider quota")
        samples = 2 if exhausted else 0 if quota or text == "unmetered success" else 1
        requests = 3 if exhausted else 0 if text == "unmetered success" else 1
        Path(binds["/dispatch-budget"]).write_text(json.dumps({
            "version": 1, "activeMillis": 1, "requests": requests,
            "completed": requests, "usageSamples": samples, "costSamples": samples, "compactions": 0, "repairs": 0,
            "input": 120 if samples else 0, "output": 30 if samples else 0,
            "cacheRead": 10 if samples else 0, "cacheWrite": 0, "cost": 0.001 if samples else 0,
            **({"providerFailure": "QUOTA_EXHAUSTED", "providerStatus": 429, "providerCode": "usage_limit_reached",
                "providerAttemptKind": "PRIMARY", "quotaRejections": 1} if quota else {"providerFailure": None}),
            "stop": {"reason": "REQUESTS", "observed": 3, "limit": 3} if exhausted else None,
            "warnings": [],
        }))
        if text == "oversized RPC payload":
            emit({"type": "message_end", "message": {"role": "assistant", "stopReason": "stop",
                                                    "content": [{"type": "text", "text": "x" * 270000}]}})
            sys.stdin.read()
            sys.exit(0)
        content = [{"type": "text", "text": "NEEDS_CLARIFICATION" if clarify else "fixture-ok"}]
        if text == "approved revision changed":
            content.insert(0, {"type": "thinking", "thinking": "SYNTHETIC_RPC_PRIVATE" + "x" * 320000})
        emit({"type": "message_end", "message": {"role": "assistant",
                                                 "stopReason": "error" if exhausted or quota else "stop", "content": content}})
        emit({"type": "agent_settled", "aborted": False})
        stats = json.loads(sys.stdin.readline())
        assert stats["type"] == "get_session_stats"
        if not quota:
            emit({"type": "response", "id": stats["id"], "command": stats["type"], "success": True,
                  "data": {"tokens": {"input": 120, "output": 30, "cacheRead": 10, "cacheWrite": 0, "total": 160},
                           "cost": 0.001, "assistantMessages": 1, "toolCalls": 2,
                           "contextUsage": {"tokens": 150, "contextWindow": 200000}, "sessionFile": "SYNTHETIC_RPC_PRIVATE"}})
        assert sys.stdin.read() == ""
        with TemporaryDirectory() as scratch:
            work = Path(scratch)
            git("clone", "--no-hardlinks", source, ".", cwd=work)
            git("checkout", "--detach", commit, cwd=work)
            if text == "reject symlink":
                (work / "new-link").symlink_to("/etc/passwd")
            elif text == "reject workflow":
                (work / ".github").mkdir()
                (work / ".github" / "blocked").write_text("synthetic\n")
            elif not clarify and text != "no workspace changes":
                if pinned:
                    (work / "issue-body.txt").write_text("issue body applied: café\n", encoding="utf-8")
                (work / "result.txt").write_text("changed\n")
                (work / "binary.dat").write_bytes(bytes([0, 1, 200, 255]))
                if text == "automatic blocked":
                    (work / "auto-block").touch()
            git("add", "-A", cwd=work)
            patch = git("diff", "--cached", "--binary", "--full-index", commit, cwd=work)
            if text == "malformed patch":
                patch = b"not a diff: SYNTHETIC_PATCH_PRIVATE\n"
            Path(binds["/dispatch.patch"]).write_bytes(patch)
    case _:
        raise AssertionError(args)
