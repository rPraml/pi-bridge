import assert from 'node:assert/strict';
import { test } from 'node:test';
import { execFileSync } from 'node:child_process';
import { cpSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';
import { ExecutionBudget, readPreviousBudget } from '../worker/execution-budget.mjs';
import { workspaceFingerprint } from '../worker/budget-runtime.mjs';
import { createHash } from 'node:crypto';
import { NativeQuotaBudget, verifyPreparedPi } from '../worker/native-quota-runtime.mjs';

const sample = {input: 120, output: 30, cacheRead: 1500, cacheWrite: 10, cost: {total: 0.003}};
const model = {provider: 'fixture', id: 'test'};
const epoch = 1_800_000_000_000;
const terminal = {type: 'response.completed', response: {status: 'completed'}};
const defaults = {activeMillis: 600_000, requests: 500, contextReserve: 16384, repeats: 8,
    uncachedTokens: 1e6, cachedTokens: 1e6, cost: 40, repairs: 10, compactions: 8};

function fixture(overrides = {}, previous, accountHash) {
    let now = 0;
    let tree = 'before';
    let saved;
    let sends = 0;
    let id = 0;
    const budget = new ExecutionBudget({...defaults, ...overrides}, {
        previous, accountHash, clock: () => now, wallClock: () => epoch, workspace: () => tree,
        persist: value => { saved = structuredClone(value); },
    });
    function send({summary = false, usage = sample, body = {turn: id++}, messages = []} = {}) {
        const ticket = budget.begin(undefined, summary);
        try {
            budget.reserve(ticket, undefined, model, body, {messages});
            // Mock transport: each actually entered attempt has already been charged.
            assert.equal(saved.requests, (previous?.requests ?? 0) + ++sends);
        } finally {
            if (ticket.sent) budget.observeStreamEvent(ticket, terminal);
            budget.finish(ticket, usage, usage !== null, {success: true});
        }
        return ticket;
    }
    function stop(reason, action = send) {
        assert.throws(() => action(), /execution stopped/);
        assert.equal(saved.stop.reason, reason);
    }
    return {budget, send, stop, saved: () => saved, sends: () => sends,
        time: t => { now = t; }, tree: t => { tree = t; }};
}

function nativeFailure(status, error, headers = new Headers(), streamError = false) {
    let saved;
    const quota = new NativeQuotaBudget(defaults, {clock: () => 0, wallClock: () => epoch, persist: value => { saved = value; }});
    const ticket = quota.begin(undefined, false);
    quota.reserve(ticket, undefined, model, {}, {messages: []});
    quota.recordProviderFailure(ticket, status, error, headers, streamError);
    quota.finish(ticket, null, false, {success: false});
    return {quota, ledger: saved};
}

test('native quota classifies typed failures and uses the latest supported reset evidence', () => {
    const headers = new Headers({'retry-after': '90', 'retry-after-ms': '120000'});
    const {quota, ledger} = nativeFailure(429, {code: 'usage_limit_reached', resets_at: epoch / 1000 + 300}, headers);
    assert.equal(ledger.providerFailure, 'QUOTA_EXHAUSTED');
    assert.equal(ledger.providerRetryAtMillis, epoch + 300_000);
    assert.equal(quota.allowsLocalWork(), false);
    assert.throws(() => quota.begin(undefined, false));
    assert.equal(nativeFailure(429, {type: 'rate_limit_exceeded'}, headers).ledger.providerFailure, 'RATE_LIMITED');
    assert.equal(nativeFailure(503, {}).ledger.providerFailure, 'TEMPORARY_PROVIDER');
    assert.equal(nativeFailure(200, {code: 'server_error'}, new Headers(), true).ledger.providerFailure, 'TEMPORARY_PROVIDER');
});

test('native quota never treats ambiguous or permanent errors as temporary', () => {
    assert.equal(nativeFailure(429, {message: 'usage_limit_reached'}).ledger.providerFailure, 'AMBIGUOUS_RATE_LIMIT');
    assert.equal(nativeFailure(429, {code: 'insufficient_quota'}).ledger.providerFailure, 'AMBIGUOUS_RATE_LIMIT');
    assert.equal(nativeFailure(401, {code: 'usage_limit_reached'}).ledger.providerFailure, 'AUTH_OR_ENTITLEMENT');
    assert.equal(nativeFailure(402, {}).ledger.providerFailure, 'BILLING_CONFIGURATION');
    assert.equal(nativeFailure(503, {code: 'invalid_request_error'}).ledger.providerFailure, 'PROVIDER_ERROR');
    assert.equal(nativeFailure(429, {code: 'rate_limit_exceeded', type: 'insufficient_permissions'})
        .ledger.providerFailure, 'PROVIDER_ERROR');
});

test('native preload refuses a provider copy shadowing the manifest', () => {
    const work = mkdtempSync(join(tmpdir(), 'quota-prepare-'));
    try {
        const modules = join(work, 'node_modules', '@earendil-works');
        const cli = 'pi-coding-agent/dist/cli.js';
        const files = [cli, 'pi-coding-agent/package.json', 'pi-coding-agent/dist/core/sdk.js',
            'pi-coding-agent/dist/core/agent-session.js', 'pi-ai/package.json', 'pi-ai/dist/compat.js',
            'pi-ai/dist/api/openai-codex-responses.lazy.js', 'pi-ai/dist/api/openai-codex-responses.js',
            'pi-ai/dist/api/openai-responses-shared.js'];
        const manifest = {};
        for (const file of files) {
            const path = join(modules, file);
            const bytes = file.endsWith('package.json') ? '{"version":"1.7.0"}' : file;
            mkdirSync(dirname(path), {recursive: true});
            writeFileSync(path, bytes);
            manifest[file] = createHash('sha256').update(bytes).digest('hex');
        }
        writeFileSync(join(modules, 'pi-coding-agent/.pi-bridge-budget.json'), JSON.stringify(manifest));
        assert.doesNotThrow(() => verifyPreparedPi(join(modules, cli)));
        mkdirSync(join(modules, 'pi-coding-agent/node_modules/@earendil-works/pi-ai'), {recursive: true});
        assert.throws(() => verifyPreparedPi(join(modules, cli)), /different provider package/);
    } finally { rmSync(work, {recursive: true, force: true}); }
});

function batch(i, {command = 'mvn verify', error = false, output = 'synthetic', tools = 1} = {}) {
    const calls = Array.from({length: tools}, (_, n) => ({type: 'toolCall', id: `${i}-${n}`, name: 'bash', arguments: {command}}));
    return [{role: 'assistant', content: calls}, ...calls.map(call => ({role: 'toolResult', toolName: call.name,
        toolCallId: call.id, isError: error, content: [{type: 'text', text: output}]}))];
}

test('hard admission stops infinite distinct turns at exactly N attempts even without usage', () => {
    const f = fixture({requests: 80});
    for (let i = 0; i < 80; i++) f.send({usage: null});
    f.stop('REQUESTS');
    assert.equal(f.sends(), 80);
    assert.equal(f.saved().usageSamples, 0);
    assert.equal(f.saved().costSamples, 0);
    assert(f.saved().warnings.includes('REQUESTS'));
});

test('normalized identical network payloads stop despite volatile item and cache IDs', () => {
    const f = fixture({repeats: 4});
    const send = i => f.send({body: {prompt_cache_key: `s${i}`, input: [{type: 'message', id: `m${i}`, content: 'same'}]}});
    for (let i = 0; i < 3; i++) send(i);
    f.stop('REPEATED_REQUEST', () => send(3));
    assert.equal(f.sends(), 3);
});

test('tool watchdog sees repeating operations across distinct prompts, not duplicated calls in one batch', () => {
    const f = fixture({repeats: 4});
    for (let i = 0; i < 3; i++) f.send({messages: batch(i, {tools: 8})});
    f.stop('REPEATED_TOOL', () => f.send({messages: batch(4)}));
    assert.equal(f.sends(), 3);
});

test('meaningful tree changes, a slow bounded build and varied tool results allow progress', () => {
    const f = fixture({repeats: 3});
    for (let i = 0; i < 200; i++) {
        if (i < 20) f.tree(`tree ${i}`);
        if (i === 20) f.time(540_000);
        f.send({body: {turn: i < 20 ? 'same' : String(i)},
            messages: batch(i, {output: i < 20 ? 'same' : String(i), tools: 8})});
    }
    assert.equal(f.sends(), 200);
    assert(f.budget.history.tool.length <= 128);
    assert(f.budget.history.request.length <= 128);
    assert.equal(f.saved().stop, null);
});

test('repair limit counts consecutive failed batches, resets on successful retry', () => {
    const f = fixture({repairs: 3});
    f.send({messages: batch(0, {error: true, tools: 16})});
    f.send({messages: batch(1)});
    assert.equal(f.saved().repairs, 0);
    f.send({messages: batch(2, {error: true, command: 'first'})});
    f.send({messages: batch(3, {error: true, command: 'second'})});
    f.stop('FAILED_REPAIRS', () => f.send({messages: batch(4, {error: true, command: 'third'})}));
    assert.equal(f.sends(), 4);
});

test('summary attempts, including unsuccessful ones, have their own cap inside total requests', () => {
    const f = fixture({compactions: 2});
    f.send();
    f.send({summary: true, usage: null});
    f.send({summary: true});
    f.stop('COMPACTIONS', () => f.send({summary: true}));
    assert.equal(f.sends(), 3);
    assert.equal(f.saved().usageSamples, 2);
});

for (const [limit, value, reason] of [['uncachedTokens', 200, 'UNCACHED_TOKENS'],
    ['cachedTokens', 2000, 'CACHED_TOKENS'], ['cost', 0.005, 'ESTIMATED_COST']]) {
    test(reason + ' stops at final observation with at most one final snapshot of overshoot', () => {
        const f = fixture({[limit]: value});
        f.send();
        f.stop(reason);
        assert.equal(f.sends(), 2);
        assert.equal(f.saved().input, 240);
        assert.equal(f.saved().output, 60);
        assert.equal(f.saved().cacheRead, 3000);
        assert.equal(f.saved().cacheWrite, 20);
        assert.equal(f.saved().cost, 0.006);
        assert.throws(() => f.send());
        assert.equal(f.sends(), 2);
    });
}

test('active high-water marks and reservations survive rehydration without charging inactive time', () => {
    const f = fixture({activeMillis: 1000});
    f.time(700);
    f.send();
    // Snapshot a request admitted just before a crash, without terminal usage.
    const pending = f.budget.begin(undefined, false);
    f.budget.reserve(pending, undefined, model, {pending: true}, {messages: []});
    f.time(999_999); // inactive time does not enter the restored segment's clock
    const restored = fixture({activeMillis: 1000}, f.saved());
    restored.time(-100); // no clock reversal credit
    restored.send();
    assert.equal(restored.saved().activeMillis, 700);
    assert.equal(restored.saved().requests, 3);
    assert.equal(restored.saved().completed, 2);
    restored.time(300);
    restored.stop('ACTIVE_TIME');
    assert.equal(restored.sends(), 1);
});

test('cancelled, stale and concurrent reservations cannot start another stream', () => {
    const f = fixture();
    const stale = f.send();
    const next = f.budget.begin(undefined, false);
    const cancelled = AbortSignal.abort();
    assert.throws(() => f.budget.begin(cancelled, false), /aborted/);
    assert.throws(() => f.budget.reserve(next, cancelled, model, {}, {messages: []}), /aborted/);
    f.stop('CONCURRENT_REQUEST', () => f.budget.reserve(stale, undefined, model, {}, {messages: []}));
    assert.equal(f.saved().requests, 1);
    const concurrent = fixture();
    concurrent.budget.begin(undefined, false);
    concurrent.stop('CONCURRENT_REQUEST', () => concurrent.budget.begin(undefined, false));
    assert.equal(concurrent.saved().requests, 0);
});

test('active heartbeat stops a stuck request independently of turns or RPC traffic', () => {
    const f = fixture({activeMillis: 1000});
    const active = f.budget.begin(undefined, false);
    f.budget.reserve(active, undefined, model, {}, {messages: []});
    f.time(1000);
    f.stop('ACTIVE_TIME', () => f.budget.checkActive());
    assert.equal(f.saved().requests, 1);
    assert.equal(f.saved().completed, 0);
    assert.throws(() => f.budget.begin(undefined, false));
});

test('overlapping setup latches the stop before the original ticket can send', () => {
    const f = fixture();
    const first = f.budget.begin(undefined, false);
    f.stop('CONCURRENT_REQUEST', () => f.budget.begin(undefined, false));
    assert.throws(() => f.budget.reserve(first, undefined, model, {}, {messages: []}), /execution stopped/);
    assert.equal(f.saved().requests, 0);
});

test('generic throttling and failures are not quota; confirmed quota ends the segment', () => {
    const f = fixture({requests: 3});
    function response(status, body) {
        const ticket = f.budget.begin(undefined, false);
        f.budget.reserve(ticket, undefined, model, {status, attempt: f.saved().requests}, {messages: []});
        f.budget.observeHttpError(ticket, status, JSON.parse(body).error);
        f.budget.finish(ticket, null, false);
    }
    response(429, '{"error":{"code":"rate_limit_exceeded","message":"usage_limit_reached"}}');
    assert.equal(f.saved().providerFailure, 'RATE_LIMITED');
    response(503, '{"error":{"type":"usage_limit_reached"}}');
    assert.equal(f.saved().providerFailure, 'PROVIDER_ERROR');
    f.time(100);
    response(429, '{"error":{"type":"usage_limit_reached"}}');
    assert.equal(f.saved().providerFailure, 'QUOTA_EXHAUSTED');
    assert.equal(f.saved().stop, null);
    assert.throws(() => f.budget.begin(undefined, false));
    // A trusted owner may load the same balance for a later segment in #18.
    const resumed = fixture({requests: 3}, f.saved());
    assert.equal(resumed.saved().providerFailure, null);
    assert.equal(resumed.saved().activeMillis, 100);
    resumed.stop('REQUESTS');
    assert.equal(resumed.saved().requests, 3);
});

function reserve(f, summary = false) {
    const ticket = f.budget.begin(undefined, summary);
    f.budget.reserve(ticket, undefined, model, {attempt: f.saved().requests}, {messages: []});
    return ticket;
}

function previousLedger() {
    const f = fixture();
    f.time(1000);
    f.send();
    f.send({summary: true, usage: null});
    const ticket = reserve(f);
    f.budget.observeHttpError(ticket, 429, {type: 'usage_limit_reached'});
    f.budget.finish(ticket, null, false);
    return {version: 1, ...f.saved()};
}

test('provider evidence is typed, bounded and never stores arbitrary provider text', async () => {
    for (const [status, error, failure, code] of [
        [429, {code: 'rate_limit_exceeded'}, 'RATE_LIMITED', 'rate_limit_exceeded'],
        [429, {type: 'usage_limit_reached'}, 'QUOTA_EXHAUSTED', 'usage_limit_reached'],
        [429, {message: 'usage_limit_reached'}, 'AMBIGUOUS_RATE_LIMIT', null],
        [429, {code: 'do-not-persist'}, 'AMBIGUOUS_RATE_LIMIT', null],
        [429, {code: 'insufficient_quota'}, 'AMBIGUOUS_RATE_LIMIT', 'insufficient_quota'],
        [429, {type: 'usage_limit_reached', code: 'rate_limit_exceeded'}, 'AMBIGUOUS_RATE_LIMIT', null],
        [429, {type: 'usage_not_included'}, 'AUTH_OR_ENTITLEMENT', 'usage_not_included'],
        [401, {type: 'usage_limit_reached'}, 'AUTH_OR_ENTITLEMENT', 'usage_limit_reached'],
        [403, {}, 'AUTH_OR_ENTITLEMENT', null],
        [402, {}, 'BILLING_CONFIGURATION', null],
        [429, {code: 'billing_hard_limit_reached'}, 'BILLING_CONFIGURATION', 'billing_hard_limit_reached'],
        [404, {code: 'model_not_found'}, 'PROVIDER_ERROR', 'model_not_found'],
        [503, {type: 'usage_limit_reached'}, 'PROVIDER_ERROR', 'usage_limit_reached'],
        [429, 'malformed do-not-persist', 'AMBIGUOUS_RATE_LIMIT', null],
        [429, {type: 'usage_limit_reached', padding: 'x'.repeat(8192)}, 'AMBIGUOUS_RATE_LIMIT', null],
    ]) {
        const f = fixture();
        const ticket = reserve(f);
        const body = typeof error === 'string' ? error : JSON.stringify({error: {message: 'do-not-persist', ...error}});
        await f.budget.observeHttpResponse(ticket, new Response(body, {status}));
        f.budget.finish(ticket, null, false);
        assert.equal(f.saved().providerFailure, failure);
        assert.equal(f.saved().providerStatus, status);
        assert.equal(f.saved().providerCode, code);
        assert.equal(f.saved().providerAttemptKind, 'PRIMARY');
        assert.equal(f.saved().providerRetryAtMillis, null);
        assert(!JSON.stringify(f.saved()).includes('do-not-persist'));
        assert(!f.budget.failureMessage().includes('do-not-persist'));
    }
});

test('retry deadlines use the longest valid future reset or header without retaining raw metadata', () => {
    for (const [reset, headers, delta] of [
        [{resets_at: epoch / 1000 + 240}, {'retry-after': '90', 'retry-after-ms': '100000'}, 240_000],
        [{resets_in_seconds: 110}, {'retry-after': '90', 'retry-after-ms': '150000'}, 150_000],
        [{resets_at: epoch / 1000 + 20}, {'retry-after': '90', 'retry-after-ms': '10'}, 90_000],
        [{}, {'retry-after': new Date(epoch + 120_000).toUTCString()}, 120_000],
        [{resets_at: epoch / 1000 - 20}, {'retry-after': '2027-01-17', 'retry-after-ms': '1e8'}, null],
        [{resets_at: Number.MAX_SAFE_INTEGER, resets_in_seconds: Number.MAX_SAFE_INTEGER},
            {'retry-after': '9999999999999999', 'retry-after-ms': '-1'}, null],
        [{resets_at: String(epoch / 1000 + 120)}, {'retry-after': '0.5'}, null],
    ]) {
        const f = fixture();
        const ticket = reserve(f, true);
        f.budget.observeHttpError(ticket, 429, {type: 'usage_limit_reached', ...reset}, new Headers(headers));
        f.budget.finish(ticket, null, false);
        assert.equal(f.saved().providerAttemptKind, 'COMPACTION');
        assert.equal(f.saved().providerRetryAtMillis, delta === null ? null : epoch + delta);
        assert.throws(() => reserve(f));
        assert(!f.budget.allowsLocalWork());
        assert.equal(f.saved().compactions, 1);
    }
});

test('raw v1 handoff carries the balance, starts gated and clears stale evidence', () => {
    const ledger = previousLedger();
    for (const raw of ['', 'null', JSON.stringify({...ledger, version: 2}),
        JSON.stringify({...ledger, requests: 1}), JSON.stringify({...ledger, input: -1}),
        JSON.stringify({...ledger, cost: '0.003'}), JSON.stringify({...ledger, other: 'x'.repeat(4096)})]) {
        assert.throws(() => readPreviousBudget(raw), /Invalid previous coding budget/);
    }
    assert.equal(readPreviousBudget(undefined), undefined);
    const previous = readPreviousBudget(JSON.stringify({...ledger, extra: 'do-not-persist', providerRetryAtMillis: epoch}));
    const f = fixture({}, previous);
    assert.equal(f.saved().providerRetryAtMillis, null);
    assert(!JSON.stringify(f.saved()).includes('do-not-persist'));
    assert(!f.budget.allowsLocalWork());
    f.time(500);
    const ticket = reserve(f);
    assert.equal(f.saved().requests, 4);
    assert.equal(f.saved().compactions, 1);
    assert.equal(f.saved().activeMillis, 1500);
    f.budget.observeStreamEvent(ticket, terminal);
    assert(!f.budget.allowsLocalWork(), 'terminal event is not sufficient until the parser and accounting settle');
    f.budget.finish(ticket, sample, true, {success: true});
    assert(f.budget.allowsLocalWork());
    assert.equal(f.saved().usageSamples, 2);
    assert.equal(f.saved().costSamples, 2);
    assert.equal(f.saved().cost, 0.006);
    assert.equal(f.saved().cacheRead, 3000);
    assert.equal(f.saved().input, 240);
    f.budget.finish(reserve(f, true), null, false, {success: true});
    assert.equal(f.saved().compactions, 2);
    assert.equal(f.saved().requests, 5);
});

test('failed, interrupted and locally stopped probes cannot send again or unlock tools', () => {
    const previous = readPreviousBudget(JSON.stringify(previousLedger()));
    const summary = fixture({}, previous);
    summary.stop('PROBE_NON_PRIMARY', () => reserve(summary, true));
    for (const [event, options, failure] of [
        [{type: 'response.failed', response: {error: {code: 'usage_limit_reached'}}}, {}, 'QUOTA_EXHAUSTED'],
        [{type: 'error', code: 'rate_limit_exceeded'}, {}, 'RATE_LIMITED'],
        [null, {}, 'PROVIDER_ERROR'],
        [null, {interrupted: true}, 'INTERRUPTED'],
        [{type: 'response.incomplete', response: {status: 'completed'}}, {success: true}, null],
        [{type: 'response.completed', response: {}}, {success: true}, null],
    ]) {
        const f = fixture({}, previous);
        const ticket = reserve(f);
        if (event) f.budget.observeStreamEvent(ticket, event);
        const finish = () => f.budget.finish(ticket, null, false, options);
        if (options.success) f.stop('PROBE_INCOMPLETE', finish);
        else finish();
        assert.equal(f.saved().providerFailure, failure);
        assert.equal(f.saved().completed, previous.completed + 1);
        assert.throws(() => reserve(f));
        assert(!f.budget.allowsLocalWork());
    }
    const unmetered = fixture({}, previous);
    const complete = reserve(unmetered);
    unmetered.budget.observeStreamEvent(complete, terminal);
    unmetered.stop('UNMETERED_USAGE', () => unmetered.budget.finish(complete, sample, false, {success: true}));
    assert(!unmetered.budget.allowsLocalWork());
    assert.throws(() => reserve(unmetered));

    const oversized = fixture({}, previous);
    const large = reserve(oversized);
    oversized.budget.observeProbeBytes(large, 1024 * 1024);
    oversized.stop('PROBE_OUTPUT', () => oversized.budget.observeProbeBytes(large, 1));
    oversized.budget.finish(large, null, false);
    assert.equal(oversized.saved().providerFailure, null);
    assert(!oversized.budget.allowsLocalWork());
    const late = fixture({}, previous);
    const slow = reserve(late);
    late.budget.observeStreamEvent(slow, terminal);
    late.time(30_000);
    late.stop('PROBE_TIME', () => late.budget.finish(slow, null, false, {success: true}));
    assert(!late.budget.allowsLocalWork());
    const exhausted = fixture({uncachedTokens: 200}, previous);
    exhausted.stop('UNCACHED_TOKENS', () => exhausted.send());
    assert(!exhausted.budget.allowsLocalWork());
});

test('replayed results and partial-success batches do not consume the failed repair budget', () => {
    const f = fixture({repairs: 2});
    const failed = batch(0, {error: true});
    f.send({messages: failed});
    f.send({messages: structuredClone(failed)});
    assert.equal(f.saved().repairs, 1);
    const mixed = batch(1, {error: true, tools: 2});
    mixed.at(-1).isError = false;
    f.send({messages: mixed});
    assert.equal(f.saved().repairs, 0);
});

test('staged and committed edits still appear in the pinned workspace fingerprint', () => {
    const cwd = mkdtempSync(join(tmpdir(), 'pibridge-budget-git-'));
    const git = (...args) => execFileSync('git', ['-c', 'user.name=Fixture', '-c', 'user.email=test@example.invalid',
        ...args], {cwd, encoding: 'utf8'}).trim();
    try {
        git('init', '-q');
        writeFileSync(join(cwd, 'file'), 'base');
        git('add', 'file');
        git('commit', '-qm', 'base');
        const base = git('rev-parse', 'HEAD');
        const fingerprint = () => workspaceFingerprint(base, cwd, () => 0);
        const initial = fingerprint();
        writeFileSync(join(cwd, 'file'), 'first');
        const edited = fingerprint();
        assert.notEqual(edited, initial);
        assert.notEqual(edited, null);
        git('add', 'file');
        assert.equal(fingerprint(), edited);
        git('commit', '-qm', 'first');
        assert.equal(fingerprint(), edited);
        writeFileSync(join(cwd, 'file'), 'second');
        git('add', 'file');
        assert.notEqual(fingerprint(), edited);
    } finally {
        rmSync(cwd, {force: true, recursive: true});
    }
});

// Optional: point at an offline Pi 1.7.0 installation's node_modules directory.
// This exercises the exact digest-checked production splices, not a copied parser.
const pinnedModules = process.env.PI_BRIDGE_TEST_PI_MODULES;
test('pinned production Codex transport admits only a completed probe (offline)', {skip: !pinnedModules}, async () => {
    const dir = mkdtempSync(join(tmpdir(), 'pibridge-budget-pinned-'));
    const fetch = globalThis.fetch;
    try {
        const modules = join(dir, 'node_modules');
        cpSync(pinnedModules, modules, {recursive: true, verbatimSymlinks: true});
        const scope = join(modules, '@earendil-works');
        const installer = fileURLToPath(new URL('../worker/install-budget-hook.mjs', import.meta.url));
        execFileSync(process.execPath, [installer, scope, dir]);
        const {stream} = await import(pathToFileURL(join(dir, 'pi-ai-dist/api/openai-codex-responses.js')));
        const {AgentSession} = await import(pathToFileURL(join(scope, 'pi-coding-agent/dist/core/agent-session.js')));
        globalThis.fetch = () => { throw new Error('test network is disabled'); };
        const previous = readPreviousBudget(JSON.stringify(previousLedger()));
        const sse = (...events) => new Response(events.map(event => `data: ${JSON.stringify(event)}\n\n`).join(''),
            {headers: {'content-type': 'text/event-stream'}});
        const messages = [{role: 'user', content: 'Synthetic continuation', timestamp: 0}];
        const fixtureModel = {...model, provider: 'openai-codex', api: 'openai-codex-responses',
            baseUrl: 'https://fixture.invalid', input: ['text'], contextWindow: 100_000, maxTokens: 512,
            cost: {input: 0, output: 0, cacheRead: 0, cacheWrite: 0}};
        const payload = Buffer.from(JSON.stringify({'https://api.openai.com/auth': {chatgpt_account_id: 'fixture'}}));
        const apiKey = `e30.${payload.toString('base64url')}.fixture`;
        const baseline = await stream(fixtureModel, {messages}, {apiKey, transport: 'sse', maxRetries: 0,
            fetch: () => sse(terminal)}).result();
        assert.equal(baseline.stopReason, 'stop', baseline.errorMessage);
        const wrongAccount = fixture({}, previous, '0'.repeat(64));
        globalThis.piBridgeBudget = wrongAccount.budget;
        wrongAccount.budget.primary = 'fixture-session';
        wrongAccount.budget.reported = new WeakSet();
        let sendsOnWrongAccount = 0;
        const blocked = await stream(fixtureModel, {messages}, {
            apiKey, sessionId: wrongAccount.budget.primary, transport: 'sse',
            fetch: () => { sendsOnWrongAccount++; return sse(terminal); },
        }).result();
        assert.equal(sendsOnWrongAccount, 0);
        assert.equal(blocked.stopReason, 'error');
        assert.equal(wrongAccount.saved().stop.reason, 'CODEX_ACCOUNT_CHANGED');
        assert.equal(wrongAccount.saved().requests, previous.requests);

        const metered = {...terminal, response: {...terminal.response, usage: {input_tokens: 30, output_tokens: 4}}};
        for (const [response, expected, failure, stop] of [
            [() => sse(metered), 'stop', null, undefined],
            [() => sse(terminal), 'error', null, 'UNMETERED_USAGE'],
            [() => new Response('{}', {status: 429, headers: {'retry-after': '1900'}}), 'error', 'AMBIGUOUS_RATE_LIMIT', undefined],
            [() => sse({type: 'response.completed', response: {}}), 'error', null, 'PROBE_INCOMPLETE'],
            [() => sse({type: 'response.incomplete', response: {status: 'incomplete',
                incomplete_details: {reason: 'max_output_tokens'}}}), 'error', null, 'PROBE_INCOMPLETE'],
            [() => sse({type: 'response.created', response: {id: 'truncated'}}), 'error', 'PROVIDER_ERROR', undefined],
            [() => sse({type: 'error', code: 'usage_limit_reached', message: 'do-not-persist'}), 'error', 'QUOTA_EXHAUSTED', undefined],
            [() => new Response('{"error":{"code":"usage_limit_reached","message":"do-not-persist"}}',
                {status: 429, headers: {'retry-after': '1900'}}), 'error', 'QUOTA_EXHAUSTED', undefined],
            [() => new Response('x'.repeat(1024 * 1024 + 1)), 'error', null, 'PROBE_OUTPUT'],
            [f => { f.time(30_000); return sse(terminal); }, 'error', null, 'PROBE_TIME'],
            [() => { throw new Error('do-not-persist'); }, 'error', 'PROVIDER_ERROR', undefined],
        ]) {
            const f = fixture({}, previous);
            f.budget.primary = 'fixture-session';
            f.budget.reported = new WeakSet();
            globalThis.piBridgeBudget = f.budget;
            const session = AgentSession.prototype;
            assert.equal(await session._checkCompaction.call({}), false);
            assert.equal(await session._runAutoCompaction.call({}), false);
            await assert.rejects(() => session.compact.call({}), /compaction admission/);
            await assert.rejects(() => session._beforeToolCall.call({}, {}), /tool admission/);
            await assert.rejects(() => session.executeBash.call({}), /tool admission/);
            let calls = 0;
            const options = {apiKey, sessionId: f.budget.primary,
                signal: new AbortController().signal, transport: 'sse', maxRetries: 99,
                fetch: (_url, request) => {
                    ++calls;
                    assert.equal(f.saved().requests, previous.requests + 1);
                    assert(!f.budget.allowsLocalWork());
                    assert.equal(request.redirect, 'error');
                    assert(!request.signal.aborted);
                    return response(f);
                }};
            const output = await stream(fixtureModel, {messages}, options).result();
            assert.equal(output.stopReason, expected, JSON.stringify({output, calls, ledger: f.saved()}));
            assert.equal(f.saved().stop?.reason, stop);
            assert.equal(f.saved().providerFailure, failure);
            assert.equal(calls, 1);
            assert(!JSON.stringify(output).includes('do-not-persist'));
            if (expected === 'stop') {
                assert(f.budget.allowsLocalWork());
                assert.equal(await session._beforeToolCall.call({_extensionRunner: {hasHandlers: () => false}}, {}), undefined);
            } else {
                assert(!f.budget.allowsLocalWork());
                assert.equal((await stream(fixtureModel, {messages}, options).result()).stopReason, 'error');
                assert.equal(calls, 1);
            }
        }
    } finally {
        delete globalThis.piBridgeBudget;
        globalThis.fetch = fetch;
        rmSync(dir, {recursive: true, force: true});
    }
});

test('failed persistence means no transport entry', () => {
    let persist = true;
    const f = new ExecutionBudget(defaults, {clock: () => 0, persist: () => { if (!persist) throw new Error('fsync'); }});
    const ticket = f.begin(undefined, false);
    persist = false;
    assert.throws(() => f.reserve(ticket, undefined, model, {}, {messages: []}), /fsync/);
});
