// Loaded only by the synthetic integration image, on a private --network none container.
import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { ExecutionBudget } from './execution-budget.mjs';

// Capture the original fetch before replacing it so Pi preserves the mock.
await import('/usr/local/lib/node_modules/@earendil-works/pi-coding-agent/dist/core/http-dispatcher.js');
const budget = new ExecutionBudget({activeMillis: 1000, requests: 1, repeats: 8, repairs: 10, compactions: 8,
    uncachedTokens: 10000, cachedTokens: 10000, cost: 1, contextReserve: 16384}, {
    clock: () => 0,
    persist: (state) => writeFileSync('/tmp/fixture-sdk-budget.json', JSON.stringify(state)),
});
globalThis.piBridgeBudget = budget;
budget.reported = new WeakSet();
const done = {type: 'response.completed', response: {status: 'completed', output: [],
    usage: {input_tokens: 67, output_tokens: 15, input_tokens_details: {cached_tokens: 7}}}};
let sends = 0;
globalThis.fetch = async (url, opts) => {
    assert(String(url).endsWith('/responses'));
    assert.equal(opts.method, 'POST');
    assert.equal(opts.redirect, 'error');
    assert.equal(budget.state.requests, ++sends);
    assert.equal(sends, 1);
    return new Response('data: ' + JSON.stringify(done) + '\n\n');
};
