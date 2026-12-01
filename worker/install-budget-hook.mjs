// Build-time adapter for Pi 1.7.0. Refuse to build when a reviewed splice changes.
// No hook is loaded for ordinary/local Pi invocations.
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const modules = process.argv[2];
const aiDist = ['pi-coding-agent/node_modules/@earendil-works/pi-ai/dist', 'pi-ai/dist']
    .find(path => existsSync(join(modules, path, 'compat.js')));
if (!aiDist) throw new Error('Cannot locate the Pi provider package');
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
                            budget.reserve(ticket, combinedSignal.signal, model, body, normalizedContext);
                        }
                        response = await (options?.fetch ?? globalThis.fetch)(url, request);`],
    ['                    const errorText = await response.text();', `                    const errorText = await response.text();
                    if (ticket) budget.observeHttpError(ticket, response.status, errorText);`],
    ['            assertSuccessfulOutput(output);\n            stream.push({ type: "done"', `            assertSuccessfulOutput(output);
            if (ticket) budget.finish(ticket, output.usage, budget.reported.has(output));
            stream.push({ type: "done"`],
    ['        catch (error) {\n            output.stopReason = options?.signal?.aborted', `        catch (error) {
            if (ticket) {
                try { budget.finish(ticket, output.usage, budget.reported.has(output)); }
                catch (stop) { error = stop; }
            }
            output.stopReason = options?.signal?.aborted`],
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
symlinkSync(join(modules, aiDist), '/opt/pi-bridge/pi-ai-dist');
