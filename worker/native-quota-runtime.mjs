// Trusted preload for a separately prepared Pi 1.7.0 installation. This is
// NOT an RPC extension. The bridge correlates this per-process ledger with
// the existing RPC settlement and exact session checkpoint.
import { createHash } from 'node:crypto';
import { createRequire } from 'node:module';
import { constants, existsSync, fstatSync, fsyncSync, ftruncateSync, openSync, readFileSync, realpathSync, writeSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { ExecutionBudget, readPreviousBudget } from './execution-budget.mjs';

const transient = new Set([500, 502, 503, 504, 529]);
const temporary = new Set(['QUOTA_EXHAUSTED', 'RATE_LIMITED', 'TEMPORARY_PROVIDER']);
const permanent = new Set(['insufficient_quota', 'billing_hard_limit_reached', 'usage_not_included', 'invalid_api_key',
    'model_not_found', 'context_length_exceeded', 'invalid_request_error', 'insufficient_permissions']);
const known = new Set([...permanent, 'usage_limit_reached', 'rate_limit_exceeded', 'server_error']);

export class NativeQuotaBudget extends ExecutionBudget {
    verifyEndpoint(url) {
        const parsed = new URL(url);
        if (parsed.origin !== 'https://chatgpt.com' || parsed.pathname !== '/backend-api/codex/responses' ||
            parsed.search || parsed.hash || parsed.username || parsed.password) this.stop('UNSUPPORTED_ENDPOINT', 1, 0);
    }

    allowsLocalWork() {
        return super.allowsLocalWork() && !temporary.has(this.state.providerFailure);
    }

    checkAdmission() {
        super.checkAdmission();
        if (temporary.has(this.state.providerFailure)) throw new Error('pi-bridge temporary provider failure');
    }

    recordProviderFailure(ticket, status, error, headers, streamError = false, receivedAt = this.wallClock()) {
        super.recordProviderFailure(ticket, status, error, headers, streamError, receivedAt);
        const fields = [error?.code, error?.type];
        const codes = new Set(fields.filter(code => known.has(code)));
        if (fields.some(value => value != null && typeof value !== 'string') || codes.size > 1 ||
            (temporary.has(this.state.providerFailure) && fields.some(code => permanent.has(code)))) {
            this.state.providerFailure = 'PROVIDER_ERROR';
            this.state.providerRetryAtMillis = null;
            this.save();
            return;
        }
        if (this.state.providerFailure !== 'PROVIDER_ERROR' || fields.some(code => permanent.has(code))) return;
        const serverFailure = codes.has('server_error');
        if ((!streamError && transient.has(status) && (!codes.size || serverFailure)) || (streamError && serverFailure)) {
            this.state.providerFailure = 'TEMPORARY_PROVIDER';
            this.save();
        }
    }
}

export function verifyPreparedPi(entry) {
    const pkg = dirname(dirname(realpathSync(entry)));
    const modules = dirname(pkg);
    if (relative(modules, realpathSync(entry)) !== 'pi-coding-agent/dist/cli.js' ||
        JSON.parse(readFileSync(join(pkg, 'package.json'), 'utf8')).version !== '1.7.0') throw new Error('Expected prepared Pi 1.7.0');
    const manifest = JSON.parse(readFileSync(join(pkg, '.pi-bridge-budget.json'), 'utf8'));
    const ai = ['pi-coding-agent/node_modules/@earendil-works/pi-ai/dist', 'pi-ai/dist'];
    const core = ['pi-coding-agent/dist/core/sdk.js', 'pi-coding-agent/dist/core/agent-session.js'];
    const files = Object.keys(manifest);
    const adapters = ai.find(path => files.includes(path + '/api/openai-codex-responses.js'));
    if (!adapters || files.length !== 9) throw new Error('Missing reviewed native adapter');
    // The pinned package exports ESM only. Use Node's search paths (not require
    // resolution conditions) and reject any nearer copy before trusting the ledger.
    const search = createRequire(join(modules, core[0])).resolve.paths('@earendil-works/pi-ai') ?? [];
    const actual = search.map(path => join(path, '@earendil-works/pi-ai'))
        .find(path => existsSync(path));
    if (!actual || realpathSync(actual) !== realpathSync(dirname(join(modules, adapters)))) {
        throw new Error('Pi resolves a different provider package');
    }
    const route = [adapters + '/compat.js', join(adapters, '../package.json'), adapters + '/api/openai-codex-responses.lazy.js'];
    const entryFiles = ['pi-coding-agent/dist/cli.js', 'pi-coding-agent/package.json'];
    const providerFiles = [adapters + '/api/openai-codex-responses.js', adapters + '/api/openai-responses-shared.js'];
    for (const file of [...core, ...entryFiles, ...route, ...providerFiles]) {
        const digest = createHash('sha256').update(readFileSync(join(modules, file))).digest('hex');
        if (digest !== manifest[file]) throw new Error('Prepared Pi sources changed');
    }
}

if (process.env.PI_BRIDGE_NATIVE_LEDGER) {
    const { PI_BRIDGE_NATIVE_LEDGER: path, PI_BRIDGE_NATIVE_ATTEMPT: attempt, PI_BRIDGE_NATIVE_ACCOUNT: accountHash,
        PI_BRIDGE_NATIVE_PREVIOUS: raw } = process.env;
    for (const key of ['PI_BRIDGE_NATIVE_LEDGER', 'PI_BRIDGE_NATIVE_ATTEMPT', 'PI_BRIDGE_NATIVE_ACCOUNT',
        'PI_BRIDGE_NATIVE_PREVIOUS', 'NODE_OPTIONS']) delete process.env[key];
    if (!/^[0-9a-f]{64}$/.test(accountHash ?? '') || !/^[0-9a-f-]{36}$/.test(attempt ?? '')) throw new Error('Invalid quota scope');
    verifyPreparedPi(process.argv[1]);
    const fd = openSync(path, constants.O_WRONLY | constants.O_NOFOLLOW);
    const st = fstatSync(fd);
    if (!st.isFile() || st.nlink !== 1 || st.size !== 0 || (st.mode & 0o777) !== 0o600) throw new Error('Invalid quota ledger');
    const limits = { contextReserve: 8192, activeMillis: 3_600_000, requests: 128, compactions: 8,
        uncachedTokens: 10_000_000, cachedTokens: 100_000_000, cost: 1000, repairs: 12, repeats: 8 };
    const budget = new NativeQuotaBudget(limits, {
        clock: () => Math.floor(performance.now()), accountHash, previous: readPreviousBudget(raw),
        persist(state) {
            const bytes = Buffer.from(JSON.stringify({version: 1, attempt, ...state}));
            if (writeSync(fd, bytes, 0, bytes.length, 0) !== bytes.length) throw new Error('Partial quota ledger');
            ftruncateSync(fd, bytes.length);
            fsyncSync(fd);
        },
    });
    budget.reported = new WeakSet();
    globalThis.piBridgeBudget = budget;
    const timer = setInterval(() => {
        try { budget.checkActive(); }
        catch { process.kill(process.pid, 'SIGTERM'); }
    }, 1000);
    timer.unref();
}
