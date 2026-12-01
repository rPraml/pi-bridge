import { closeSync, constants, fstatSync, fsyncSync, ftruncateSync, lstatSync, openSync, readSync, readlinkSync, writeSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { ExecutionBudget } from './execution-budget.mjs';

const varName = 'PI_BRIDGE_CODING_LIMITS';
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
        clock, workspace: () => workspaceFingerprint(base),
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
        try { budget.checkActive(); }
        catch { process.kill(process.pid, 'SIGTERM'); }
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
