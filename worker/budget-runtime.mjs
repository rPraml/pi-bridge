import { closeSync, constants, fstatSync, fsyncSync, ftruncateSync, lstatSync, openSync, readSync, readlinkSync, readdirSync, statfsSync, writeSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { ExecutionBudget, readPreviousBudget } from './execution-budget.mjs';

const varName = 'PI_BRIDGE_CODING_LIMITS';
const previousRaw = process.env.PI_BRIDGE_PREVIOUS_BUDGET;
const durable = process.env.PI_BRIDGE_DURABLE_SESSION === '1';
const accountHash = process.env.PI_BRIDGE_CODEX_ACCOUNT_HASH;
delete process.env.PI_BRIDGE_CODEX_ACCOUNT_HASH;
if (durable && !/^[0-9a-f]{64}$/.test(accountHash ?? '')) throw new Error('Missing authorized Codex account');
delete process.env.PI_BRIDGE_PREVIOUS_BUDGET;
delete process.env.PI_BRIDGE_DURABLE_SESSION;
if (previousRaw !== undefined && !process.env[varName]) throw new Error('Missing coding limits for probe');
if (process.env[varName]) {
    const limits = JSON.parse(process.env[varName]);
    const base = process.env.PI_BRIDGE_BASE_COMMIT;
    if (!/^[0-9a-f]{40}$/.test(base ?? '')) throw new Error('Missing pinned coding base');
    // Do not pass runtime configuration to tools or SDK subprocesses.
    delete process.env[varName];
    delete process.env.NODE_OPTIONS;
    delete process.env.PI_BRIDGE_BASE_COMMIT;
    const fd = openSync('/dispatch-budget', constants.O_WRONLY | constants.O_NOFOLLOW);
    const clock = () => Math.floor(performance.now());
    const budget = new ExecutionBudget(limits, {
        clock, durable, accountHash, previous: readPreviousBudget(previousRaw), workspace: () => workspaceFingerprint(base),
        persist(state) {
            const bytes = Buffer.from(JSON.stringify({version: 1, ...state}));
            // Single writer on a pre-created inode. An interrupted write is
            // treated as unknown (never as a fresh zero balance) by the host.
            if (writeSync(fd, bytes, 0, bytes.length, 0) !== bytes.length) throw new Error('incomplete budget write');
            ftruncateSync(fd, bytes.length);
            fsyncSync(fd);
        },
        warn: (metric, value, limit) => process.stderr.write(`pi-bridge: approaching ${metric} (${value}/${limit})\n`),
    });
    const timer = setInterval(() => {
        try {
            budget.checkActive();
            if (durable) {
                const fs = statfsSync('/workspace');
                const headroom = fs.bavail * fs.bsize;
                if (headroom < 32 * 1024 * 1024 || fs.ffree < 1024) budget.stop('CHECKPOINT_STORAGE', headroom, 32 * 1024 * 1024);
                const files = readdirSync('/dispatch-sessions');
                if (files.length > 1) budget.stop('CHECKPOINT_STORAGE', files.length, 1);
                for (const file of files) {
                    const size = lstatSync(`/dispatch-sessions/${file}`).size;
                    if (size >= 24 * 1024 * 1024) budget.stop('CHECKPOINT_STORAGE', size, 24 * 1024 * 1024);
                }
            }
        } catch { process.kill(process.pid, 'SIGTERM'); }
    }, 1000);
    timer.unref();
    // The pinned SDK and transport patch share this process-local guard.
    globalThis.piBridgeBudget = budget;
    budget.reported = new WeakSet();
}

export function workspaceFingerprint(base, cwd = process.cwd(), clock = () => performance.now()) {
    // Compare with the pinned checkout rather than the mutable index. A task
    // can stage or commit real edits between tool calls.
    const git = (...args) => {
        const listed = spawnSync('git', ['-c', 'core.fsmonitor=false', ...args], {
            cwd, encoding: 'utf8', timeout: 250, maxBuffer: 128 * 1024,
        });
        return listed.status === 0 && !listed.stdout.includes('\ufffd') ? listed.stdout : null;
    };
    const tracked = git('diff', '--name-only', '-z', '--no-ext-diff', '--no-textconv', '--no-renames',
        '--ignore-submodules=all', base, '--');
    if (tracked === null) return null;
    const untracked = git('ls-files', '--others', '--exclude-standard', '-z');
    if (untracked === null) return null;
    const paths = [...new Set((tracked + untracked).split('\0').filter(Boolean))].sort();
    if (paths.length > 2048) return null;
    const deadline = clock() + 500;
    const hash = createHash('sha256');
    const buffer = Buffer.alloc(32768);
    let left = 16 * 1024 * 1024;
    for (const name of paths) {
        if (clock() > deadline) return null;
        const path = cwd + '/' + name;
        hash.update(name + '\0');
        let file;
        try {
            const stat = lstatSync(path);
            hash.update(String(stat.mode) + '\0');
            if (stat.isSymbolicLink()) hash.update(readlinkSync(path));
            else if (stat.isFile()) {
                file = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
                const opened = fstatSync(file);
                if (!opened.isFile() || opened.size > left) return null;
                const content = createHash('sha256');
                let size;
                while ((size = readSync(file, buffer, 0, buffer.length, null)) !== 0) {
                    left -= size;
                    if (left < 0 || clock() > deadline) return null;
                    content.update(buffer.subarray(0, size));
                }
                hash.update(content.digest());
            }
        } catch (error) {
            if (error.code !== 'ENOENT') return null;
            hash.update('missing');
        } finally {
            if (file !== undefined) closeSync(file);
        }
        hash.update('\0');
    }
    return hash.digest('hex');
}
