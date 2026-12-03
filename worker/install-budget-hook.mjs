// Build-time adapter for Pi 1.7.0. Refuse to build when a reviewed splice changes.
// No hook is loaded for ordinary/local Pi invocations.
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const modules = process.argv[2];
const aiDist = ['pi-coding-agent/node_modules/@earendil-works/pi-ai/dist', 'pi-ai/dist']
    .find(path => existsSync(join(modules, path, 'compat.js')));
if (!aiDist) throw new Error('Cannot locate the Pi provider package');
const patched = {};
function patch(file, reviewedDigest, replacements) {
    const path = join(modules, file);
    let source = readFileSync(path, 'utf8');
    // A new call site or control-flow change can leave every splice intact.
    if (createHash('sha256').update(source).digest('hex') !== reviewedDigest) {
        throw new Error(`Re-review the Pi budget adapter: unexpected source digest for ${file}`);
    }
    for (const [needle, replacement] of replacements) {
        if (source.split(needle).length !== 2) throw new Error(`Unexpected Pi source: ${file}: ${needle}`);
        source = source.replace(needle, replacement);
    }
    writeFileSync(path, source);
    patched[file] = createHash('sha256').update(source).digest('hex');
}
if (JSON.parse(readFileSync(join(modules, 'pi-coding-agent/package.json'))).version !== '1.7.0' ||
    JSON.parse(readFileSync(join(modules, aiDist, '../package.json'))).version !== '1.7.0') {
    throw new Error('Review the budget hook against the new Pi version');
}
patch('pi-coding-agent/dist/core/sdk.js', '3a7c93000e0f84b4e6c8460dfdc3aab0f823bd6490cc1cf36183e5677feffb18', [
    ['import { join } from "node:path";', `import { join } from "node:path";
import { estimateContextTokens } from './compaction/index.js';`],
    ['    const settingsManager = options.settingsManager ?? SettingsManager.create(cwd, agentDir);', `    const settingsManager = options.settingsManager ?? SettingsManager.create(cwd, agentDir);
    if (globalThis.piBridgeBudget) {
        settingsManager.applyOverrides({ retry: { enabled: false, maxRetries: 0 },
            compaction: { enabled: true, reserveTokens: globalThis.piBridgeBudget.limits.contextReserve } });
    }`],
    ['            const requestOptions = buildRequestOptions(options);', `            const requestOptions = buildRequestOptions(options);
            const budget = globalThis.piBridgeBudget;
            if (budget) {
                budget.checkAdmission();
                budget.primary = sessionManager.getSessionId();
                if (model.provider !== 'openai-codex' || model.api !== 'openai-codex-responses') {
                    budget.stop('UNSUPPORTED_TRANSPORT', 1, 0);
                }
                const estimate = estimateContextTokens(context.messages).tokens;
                const headroom = options?.sessionId === budget.primary ? budget.limits.contextReserve : 0;
                budget.check('CONTEXT', estimate, Math.max(1, model.contextWindow - headroom));
                // No speculative cache warming and no alternate transport.
                return modelRuntime.streamSimple(model, context, {...requestOptions, transport: 'sse', maxRetries: 0});
            }`],
]);
// Suppress even local compaction preparation/recovery before the gate opens.
// In particular _checkCompaction can edit the transcript before asking for a summary.
patch('pi-coding-agent/dist/core/agent-session.js', '3b3fd8453952e6c892d80f1e04f38462736c4758681a38ca1a865bf73ccb844f', [
    ['    async _beforeToolCall({ toolCall, args }, parentToolCallId) {', `    async _beforeToolCall({ toolCall, args }, parentToolCallId) {
        if (globalThis.piBridgeBudget?.allowsLocalWork() === false) throw new Error('pi-bridge tool admission blocked');`],
    ['    async executeBash(command, onChunk, options) {', `    async executeBash(command, onChunk, options) {
        if (globalThis.piBridgeBudget?.allowsLocalWork() === false) throw new Error('pi-bridge tool admission blocked');`],
    ['    async compact(customInstructions) {', `    async compact(customInstructions) {
        if (globalThis.piBridgeBudget?.allowsLocalWork() === false) throw new Error('pi-bridge compaction admission blocked');`],
    ['    async _checkCompaction(assistantMessage, skipAbortedCheck = true) {', `    async _checkCompaction(assistantMessage, skipAbortedCheck = true) {
        if (globalThis.piBridgeBudget?.allowsLocalWork() === false) return false;`],
    ['    async _runAutoCompaction(reason, willRetry) {', `    async _runAutoCompaction(reason, willRetry) {
        if (globalThis.piBridgeBudget?.allowsLocalWork() === false) return false;`],
]);
patch(join(aiDist, 'api/openai-codex-responses.js'), '2ad1b8b3f345b2c913fbc7ba16d1cc81e422f1a50e0db555793d14287895dbf4', [
    ['        try {\n            const apiKey = options?.apiKey;', `        const budget = globalThis.piBridgeBudget;
        let ticket;
        try {
            if (budget) {
                if (options?.transport !== 'sse' || model.provider !== 'openai-codex' || model.api !== 'openai-codex-responses') {
                    budget.stop('UNSUPPORTED_TRANSPORT', 1, 0);
                }
                ticket = budget.begin(options?.signal, options?.sessionId !== budget.primary);
            }
            const apiKey = options?.apiKey;`],
    ['            const maxRetries = options?.maxRetries ?? DEFAULT_MAX_RETRIES;', `            const maxRetries = budget ? 0 : (options?.maxRetries ?? DEFAULT_MAX_RETRIES);`],
    [`                        response = await (options?.fetch ?? globalThis.fetch)(resolveCodexUrl(model.baseUrl), {
                            method: "POST",
                            headers: sseHeaders,
                            body: sseBody,
                            signal: combinedSignal.signal,
                        });`, `                        const url = resolveCodexUrl(model.baseUrl);
                        const request = { method: "POST", headers: sseHeaders, body: sseBody, signal: combinedSignal.signal };
                        if (ticket) {
                            // Undici fetch can replay a buffered body once on HTTP 421
                            // below Pi's retry loop. Provide a one-shot body instead.
                            const bytes = typeof sseBody === "string" ? new TextEncoder().encode(sseBody) : sseBody;
                            sseHeaders.set("content-length", String(bytes.byteLength));
                            request.body = new ReadableStream({ start(controller) {
                                controller.enqueue(bytes);
                                controller.close();
                            } });
                            request.duplex = "half";
                            request.redirect = "error";
                            budget.verifyEndpoint?.(url);
                            budget.verifyAccount(sseHeaders.get("chatgpt-account-id"));
                            budget.reserve(ticket, combinedSignal.signal, model, body, normalizedContext);
                            // Keep the probe deadline attached after Pi's headers-only cleanup.
                            request.signal = AbortSignal.any([request.signal, options?.signal, ticket.timeout].filter(Boolean));
                        }
                        response = await (options?.fetch ?? globalThis.fetch)(url, request);
                        if (ticket) ticket.status = response.status;`],
    ['                    const errorText = await response.text();', `                    if (ticket) {
                        await budget.observeHttpResponse(ticket, response);
                        throw new Error('pi-bridge provider response failed');
                    }
                    const errorText = await response.text();`],
    ['            await processStream(response, output, stream, model, grammarToolInputProperties, options);', `            const probeOptions = ticket?.timeout
                ? {...options, signal: AbortSignal.any([options?.signal, ticket.timeout].filter(Boolean))}
                : options;
            await processStream(response, output, stream, model, grammarToolInputProperties, probeOptions, budget && ticket ? {
                event: event => budget.observeStreamEvent(ticket, event),
                bytes: ticket.probe ? count => budget.observeProbeBytes(ticket, count) : undefined,
            } : undefined);`],
    ['async function processStream(response, output, stream, model, grammarToolInputProperties, options) {\n    await processResponsesStream(mapCodexEvents(parseSSE(response, options?.signal), output, model, options?.onProviderStreamEvent)', `async function processStream(response, output, stream, model, grammarToolInputProperties, options, guard) {
    await processResponsesStream(mapCodexEvents(parseSSE(response, options?.signal, guard?.bytes), output, model, options?.onProviderStreamEvent, guard?.event)`],
    ['async function* mapCodexEvents(events, output, model, onProviderStreamEvent) {\n    for await (const event of events) {', `async function* mapCodexEvents(events, output, model, onProviderStreamEvent, observe) {
    for await (const event of events) {
        observe?.(event);`],
    ['async function* parseSSE(response, signal) {', 'async function* parseSSE(response, signal, observeBytes) {'],
    ['            const events = done ? sse.end() : sse.push(value);', `            if (!done) observeBytes?.(value.byteLength);
            // Pi normally tolerates a final frame without a blank line. The probe
            // must not open the gate on an EOF-flushed, potentially torn frame.
            const events = done ? (observeBytes ? [] : sse.end()) : sse.push(value);`],
    ['            assertSuccessfulOutput(output);\n            stream.push({ type: "done"', `            assertSuccessfulOutput(output);
            if (ticket) budget.finish(ticket, output.usage, budget.reported.has(output), {success: true});
            stream.push({ type: "done"`],
    ['            output.errorMessage = formatProviderError(normalizeProviderError(error));\n            stream.push({ type: "error"', `            if (budget) {
                if (ticket) {
                    try { budget.finish(ticket, output.usage, budget.reported.has(output), {success: false, interrupted: options?.signal?.aborted}); }
                    catch { /* The ledger may already contain the local stop. Never echo the exception. */ }
                }
                delete output.rawStopReason;
                if (ticket?.probe) output.content.length = 0;
                output.errorMessage = budget.failureMessage();
            }
            else {
                output.errorMessage = formatProviderError(normalizeProviderError(error));
            }
            stream.push({ type: "error"`],
]);
patch(join(aiDist, 'api/openai-responses-shared.js'), 'b3a84cba157b7284d56ecf1b32d5204076d93e41668a7f05a747d069bbff9e43', [
    ['            const inputDetails = response.usage.input_tokens_details;', `            const rawUsage = response.usage;
            const read = rawUsage.input_tokens_details?.cached_tokens ?? 0;
            const write = rawUsage.input_tokens_details?.cache_write_tokens ?? 0;
            if ([rawUsage.input_tokens, rawUsage.output_tokens, read, write]
                .every(value => Number.isSafeInteger(value) && value >= 0) && read <= rawUsage.input_tokens - write) {
                globalThis.piBridgeBudget?.reported.add(output);
            }
            const inputDetails = response.usage.input_tokens_details;`],
]);
// Seal the ESM entry, manifest and lazy import route used by the native preload.
for (const file of ['pi-coding-agent/dist/cli.js', 'pi-coding-agent/package.json',
    join(aiDist, '../package.json'), join(aiDist, 'compat.js'), join(aiDist, 'api/openai-codex-responses.lazy.js')]) {
    patched[file] = createHash('sha256').update(readFileSync(join(modules, file))).digest('hex');
}
writeFileSync(join(modules, 'pi-coding-agent', '.pi-bridge-budget.json'), JSON.stringify(patched));
symlinkSync(join(modules, aiDist), join(process.argv[3] ?? '/opt/pi-bridge', 'pi-ai-dist'));
