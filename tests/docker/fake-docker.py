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
            (root / f"{cid}.started").touch()
            if check == "block":
                print("SYNTHETIC_VERIFIER_WAITING", flush=True)
                time.sleep(60)
            if check == "fail":
                print("SYNTHETIC_TRUNCATED_PREFIX" + "x" * 100000 + "SYNTHETIC_VERIFIER_STDOUT", flush=True)
                print("SYNTHETIC_VERIFIER_STDERR\x1b", file=sys.stderr, flush=True)
                sys.exit(7)
            print("SYNTHETIC_SUCCESS_OUTPUT")
            sys.exit(0)
        commit = value("--bridge-code", create)
        request = json.loads(sys.stdin.readline())
        assert request["type"] == "prompt"
        approved = json.loads("{" + request["message"].split("\n{", 1)[1])["approvedComments"]
        text = approved[0]["text"]

        def emit(event):
            print(json.dumps(event), flush=True)

        emit({"type": "response", "id": request["id"], "command": "prompt", "success": True, "data": {"disposition": "started"}})
        emit({"type": "message_end", "message": {"role": "assistant", "stopReason": "stop", "content": []}})
        emit({"type": "agent_settled", "aborted": False})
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
            else:
                (work / "result.txt").write_text("changed\n")
                (work / "binary.dat").write_bytes(bytes([0, 1, 200, 255]))
            git("add", "-A", cwd=work)
            Path(binds["/dispatch.patch"]).write_bytes(git("diff", "--cached", "--binary", "--full-index", commit, cwd=work))
    case _:
        raise AssertionError(args)
