import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ExecutionBudget } from '../worker/execution-budget.mjs';

const sample = {input: 120, output: 30, cacheRead: 1500, cacheWrite: 10, cost: {total: 0.003}};
const model = {provider: 'fixture', id: 'test'};
const defaults = {activeMillis: 600_000, requests: 500, contextReserve: 16384, repeats: 8,
    uncachedTokens: 1e6, cachedTokens: 1e6, cost: 40, repairs: 10, compactions: 8};

function fixture(overrides = {}, previous) {
    let now = 0;
    let tree = 'before';
    let saved;
    let sends = 0;
    let id = 0;
    const budget = new ExecutionBudget({...defaults, ...overrides}, {
        previous, clock: () => now, workspace: () => tree, persist: value => { saved = structuredClone(value); },
    });
    function send({summary = false, usage = sample, body = {turn: id++}, messages = []} = {}) {
        const ticket = budget.begin(undefined, summary);
        try {
            budget.reserve(ticket, undefined, model, body, {messages});
            // Mock transport: each actually entered attempt has already been charged.
            assert.equal(saved.requests, (previous?.requests ?? 0) + ++sends);
        } finally {
            budget.finish(ticket, usage, usage !== null);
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

test('failed persistence means no transport entry', () => {
    let persist = true;
    const f = new ExecutionBudget(defaults, {clock: () => 0, persist: () => { if (!persist) throw new Error('fsync'); }});
    const ticket = f.begin(undefined, false);
    persist = false;
    assert.throws(() => f.reserve(ticket, undefined, model, {}, {messages: []}), /fsync/);
});
