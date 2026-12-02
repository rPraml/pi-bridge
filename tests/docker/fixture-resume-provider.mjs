// Imported only by the synthetic image; the container has --network none.
import assert from 'node:assert/strict';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { zstdDecompressSync } from 'node:zlib';

await import('/usr/local/lib/node_modules/@earendil-works/pi-coding-agent/dist/core/http-dispatcher.js');
const budget = globalThis.piBridgeBudget;
const git = (...args) => execFileSync('git', args, {encoding: 'utf8'}).trim();
const finish = (output = []) => ({type: 'response.completed', response: {status: 'completed', output,
    usage: {input_tokens: 67, output_tokens: 15, input_tokens_details: {cached_tokens: 7}}}});
const sse = (...events) => new Response(events.map(event => 'data: ' + JSON.stringify(event) + '\n\n').join(''));
const tool = (id, command) => {
    const item = {type: 'function_call', name: 'bash', id: 'fc_' + id, call_id: 'call_' + id,
        arguments: JSON.stringify({command}), status: 'completed'};
    return sse({type: 'response.output_item.added', output_index: 0, item: {...item, arguments: '', status: 'in_progress'}},
        {type: 'response.output_item.done', output_index: 0, item}, finish([item]));
};

const done = () => {
    const item = {type: 'message', id: 'msg_final', status: 'completed', role: 'assistant',
        content: [{type: 'output_text', text: 'Fixture complete.', annotations: []}]};
    return sse({type: 'response.output_item.added', output_index: 0, item: {...item, content: []}},
        {type: 'response.output_item.done', output_index: 0, item}, finish([item]));
};

const fixtureFetch = async (url, opts) => {
    assert(String(url).endsWith('/responses'));
    assert.equal(opts.redirect, 'error');
    const bytes = Buffer.from(await new Response(opts.body).arrayBuffer());
    const body = JSON.parse(opts.headers.get('content-encoding') === 'zstd' ? zstdDecompressSync(bytes) : bytes);
    const context = JSON.stringify(body.input);
    const turn = budget.state.requests;
    if (context.includes('no workspace changes')) {
        assert.equal(turn, 1);
        return done();
    }
    assert.equal((context.match(/quota fixture (?:ordinary|edited|crash|cancel|limit|lost|moved|revoked|interrupted|switched|missing|torn)/g) || []).length, 1);
    if (turn === 1) {
        return tool('first', `printf 'first\\n' >> effects; printf 'ignored\\n' > progress.ignored; printf 'untracked\\n' > scratch.txt; \
            printf 'committed\\n' > committed.txt; git add committed.txt; git -c user.name=Fixture -c user.email=fixture@example.invalid commit -m checkpoint; \
            printf 'staged\\n' > index.txt; git add index.txt; printf 'working\\n' > index.txt; \
            printf 'staged\\n' > tracked.ignored; git add -f tracked.ignored; printf 'working\\n' > tracked.ignored`);
    }
    assert.equal(readFileSync('progress.ignored', 'utf8'), 'ignored\n');
    assert.equal(readFileSync('scratch.txt', 'utf8'), 'untracked\n');
    assert.equal(readFileSync('index.txt', 'utf8'), 'working\n');
    assert.equal(git('show', ':index.txt'), 'staged');
    assert.equal(git('show', ':tracked.ignored'), 'staged');
    assert.equal(git('show', 'HEAD:committed.txt'), 'committed');
    assert.match(context, /call_first/);
    assert.equal(context.includes('Continue the same approved assignment'), turn >= 3);
    if (turn <= 3) {
        assert.equal(readFileSync('effects', 'utf8'), 'first\n');
        if (turn === 3 && /quota fixture (?:crash|interrupted)/.test(context)) {
            writeFileSync('newer.ignored', 'private progress before unexpected container loss\n');
            // No timer-driven assertion and no real network. The test removes the container.
            return new Promise((_resolve, reject) => opts.signal.addEventListener('abort', () => reject(new Error('fixture aborted'))));
        }
        return new Response(JSON.stringify({error: {type: 'usage_limit_reached', message: 'SYNTHETIC_RPC_PRIVATE'}}),
            {status: 429, headers: {'Retry-After': '1800'}});
    }
    if (turn === 4) {
        assert.equal(readFileSync('effects', 'utf8'), 'first\n');
        assert(!existsSync('/home/worker/fixture-marker'));
        return tool('next', "printf 'second\\n' >> effects; printf 'changed\\n' > result.txt; printf 'fixture' > binary.dat");
    }
    assert.equal(turn, 5);
    assert.equal(readFileSync('effects', 'utf8'), 'first\nsecond\n');
    writeFileSync('index-before-export.ignored', readFileSync('.git/index'));
    return done();
};

globalThis.fetch = async (...args) => {
    try {
        return await fixtureFetch(...args);
    } catch (error) {
        writeFileSync('.fixture-error.ignored', String(error.stack));
        throw error;
    }
};
