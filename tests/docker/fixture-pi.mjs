#!/usr/local/bin/node
import assert from "node:assert/strict";
import fs from "node:fs";
import { once } from "node:events";
import { spawn, spawnSync } from "node:child_process";
import { createInterface } from "node:readline";
import { FileAuthStorageBackend } from "/usr/local/lib/node_modules/@earendil-works/pi-coding-agent/dist/core/auth-storage.js";

const auth = "/pi-agent/auth.json";
const cacheMark = "/cache/maven/fixture-marker";
const taskMarks = ["/workspace/fixture-marker", "/home/worker/fixture-marker", "/tmp/fixture-marker"];
const emit = (event) => console.log(JSON.stringify(event));

function git(ip, repo, overrides = {}) {
    return spawnSync("git", ["ls-remote", `ssh://worker@${ip}:2222/srv/${repo}.git`], {
        encoding: "utf8", timeout: 5000, env: { ...process.env, ...overrides },
    });
}

async function smokeRealPi() {
    // Run the unmodified Pi binary with exactly the worker's production flags and mounts, without a model call.
    const pi = spawn("real-pi", process.argv.slice(2), {stdio: ["pipe", "pipe", "ignore"]});
    const timeout = setTimeout(() => pi.kill("SIGKILL"), 8000);
    try {
        const exited = once(pi, "exit");
        pi.stdin.write('{"id":"state-test","type":"get_state"}\n');
        for await (const line of createInterface({input: pi.stdout})) {
            const state = JSON.parse(line);
            if (state.id !== "state-test") continue;
            assert.equal(state.success, true);
            assert.equal(state.data.isStreaming, false);
            pi.stdin.end();
            assert.deepEqual(await exited, [0, null]);
            return;
        }
        assert.fail("real Pi did not answer get_state");
    } finally {
        clearTimeout(timeout);
        pi.kill();
    }
}

async function probe(ip, hostOnly) {
    assert.notEqual(process.getuid(), 0);
    assert.notEqual(process.getgid(), 0);
    assert.equal(process.cwd(), "/workspace");
    for (const path of [hostOnly, "/var/run/docker.sock", "/run/docker.sock", "/root/.ssh", "/home/worker/.ssh"]) {
        assert(!fs.existsSync(path));
    }
    for (const key of ["PI_BRIDGE_TEST_HOST_SECRET", "SSH_AUTH_SOCK", "DOCKER_HOST", "OPENAI_API_KEY", "GITHUB_TOKEN"]) {
        assert(!(key in process.env));
    }
    for (const path of ["/credentials/git_key", "/credentials/known_hosts"]) {
        assert(fs.readFileSync(path).length > 0);
        assert.throws(() => fs.openSync(path, "a"), {code: "EROFS"});
    }
    for (const [command, args, version] of [
        ["real-pi", ["--version"], /1\.7\.0/],
        ["node", ["--version"], /v24\./],
        ["java", ["-version"], /25.*|Temurin/],
        ["mvn", ["--version"], /Apache Maven (3\.(9|[1-9][0-9])\.|[4-9]\.)/],
        ["git", ["--version"], /git version/],
    ]) {
        const checked = spawnSync(command, args, {encoding: "utf8", timeout: 5000});
        assert.equal(checked.status, 0, command);
        assert.match(checked.stdout + checked.stderr, version);
    }
    await smokeRealPi();
    const allowed = git(ip, "allowed");
    assert.equal(allowed.status, 0, allowed.stderr);
    assert.equal(git(ip, "denied").status, 128);
    const [ssh, ...flags] = process.env.GIT_SSH_COMMAND.split(" ");
    const denied = spawnSync(ssh, [...flags, "-p", "2222", `worker@${ip}`, "git-upload-pack '/srv/denied.git'"], {timeout: 5000});
    assert.equal(denied.status, 42);
    const noIdentity = git(ip, "allowed", {GIT_SSH_COMMAND: process.env.GIT_SSH_COMMAND.replace("/credentials/git_key", "/tmp/nonexistent")});
    assert.match(noIdentity.stderr, /Permission denied \(publickey\)/);
    const noTrust = git(ip, "allowed", {GIT_SSH_COMMAND: process.env.GIT_SSH_COMMAND.replace("/credentials/known_hosts", "/dev/null")});
    assert.match(noTrust.stderr, /Host key verification failed/);

    // Exercise Pi 1.7.0's real auth locking/write path with a simulated refresh, not a provider login.
    const storage = new FileAuthStorageBackend(auth);
    await storage.withLockAsync((current) => {
        const data = JSON.parse(current);
        assert.equal(data.fixture.access, "synthetic-expired");
        data.fixture.access = "synthetic-refreshed";
        return {next: JSON.stringify(data)};
    });
    for (const path of [...taskMarks, cacheMark]) fs.writeFileSync(path, "synthetic");
}

for await (const line of createInterface({ input: process.stdin })) {
    const { id, type, message } = JSON.parse(line);
    if (type === "get_session_stats") {
        emit({type: "response", id, command: type, success: true,
            data: {tokens: {input: 120, output: 30, cacheRead: 10, cacheWrite: 0, total: 160}, cost: 0.001,
                assistantMessages: 1, toolCalls: 2, contextUsage: {tokens: 150, contextWindow: 200000},
                sessionFile: "SYNTHETIC_RPC_PRIVATE"}});
        continue;
    }
    assert.equal(type, "prompt");
    emit({ type: "response", id, command: "prompt", success: true, data: { disposition: "started" } });
    const [op, ip, hostOnly] = message.trim().split(" ");
    if (message.startsWith("Implement the approved coding request")) {
        assert.equal(process.cwd(), "/workspace");
        assert.equal(fs.readFileSync("result.txt", "utf8"), "base\n");
        for (const path of ["/run/docker.sock", "/var/run/docker.sock", "/credentials/git_key", "/home/worker/.config/gh", "/cache/maven/fixture-marker"]) {
            assert(!fs.existsSync(path));
        }
        for (const key of ["GH_TOKEN", "GITHUB_TOKEN", "SSH_AUTH_SOCK", "DOCKER_HOST"]) assert(!(key in process.env));
        assert.throws(() => fs.openSync("/dispatch-auth.json", "a"), {code: "EROFS"});
        assert.throws(() => fs.openSync("/dispatch-source/config", "a"), {code: "EROFS"});
        const parent = "/fixture/parent/1/parent-1.pom";
        const seed = "/opt/pi-bridge/maven-seed" + parent;
        const privateCopy = "/maven-local" + parent;
        assert.match(fs.readFileSync(privateCopy, "utf8"), /trusted-image/);
        assert.throws(() => fs.openSync(seed, "a"), {code: "EROFS"});
        fs.writeFileSync(privateCopy, "coding must not poison the verifier");
        fs.writeFileSync("/maven-local/coding-only-marker", "synthetic");
        await smokeRealPi();
        assert.match(fs.readFileSync(auth, "utf8"), /synthetic-github/);
        fs.writeFileSync(auth, "synthetic refresh stays in the container");
        const approved = JSON.parse(message.slice(message.indexOf("\n{") + 1)).approvedComments;
        assert.equal(approved.length, 1);
        if (approved[0].text === "approved revision changed") {
            const delta = "SYNTHETIC_RPC_PRIVATE" + "x".repeat(64 * 1024);
            for (let i = 0; i < 160; i++) {
                emit({type: "message_update", usage: {}, assistantMessageEvent: {type: "text_delta", contentIndex: 0, delta}});
                process.stderr.write("SYNTHETIC_RPC_PRIVATE" + "x".repeat(8192));
            }
            emit({messages: Array.from({length: 6}, () => ({role: "toolResult", content: [{type: "text", text: delta}]})),
                type: "agent_end", willRetry: false});
        }
        if (approved[0].text === "oversized RPC payload") {
            emit({type: "message_end", message: {role: "assistant", stopReason: "stop", content: [{type: "text", text: "x".repeat(270000)}]}});
            continue;
        }
        if (approved[0].text === "reject symlink") {
            fs.symlinkSync("/etc/passwd", "new-link");
        } else if (approved[0].text === "reject workflow") {
            fs.mkdirSync(".github/workflows", {recursive: true});
            fs.writeFileSync(".github/workflows/no.yml", "synthetic\n");
        } else {
            fs.writeFileSync("result.txt", "changed\n");
            fs.writeFileSync("binary.dat", Buffer.from([0, 1, 200, 255]));
        }
    } else if (op === "block") {
        spawn("sleep", ["180"], { detached: true, stdio: "ignore" }).unref();
        setInterval(() => {}, 1000);
        continue;
    } else if (op === "probe") {
        await probe(ip, hostOnly);
    } else if (op === "cache") {
        for (const path of taskMarks) assert(!fs.existsSync(path));
        assert(fs.existsSync(cacheMark));
        assert.equal(JSON.parse(fs.readFileSync(auth)).fixture.access, "synthetic-refreshed");
    } else if (op === "offline") {
        for (const path of ["/credentials/git_key", "/credentials/known_hosts"]) assert(!fs.existsSync(path));
        assert.deepEqual(Object.keys(await import("node:os").then((os) => os.networkInterfaces())), ["lo"]);
    } else {
        throw new Error("unknown fixture task");
    }
    const content = [{type: "text", text: "fixture-ok"}];
    if (message.includes('"text":"approved revision changed"')) {
        content.unshift({type: "thinking", thinking: "SYNTHETIC_RPC_PRIVATE" + "x".repeat(320000)});
    }
    emit({ type: "message_end", message: {role: "assistant", stopReason: "stop", content} });
    emit({ type: "agent_settled", aborted: false });
}
