// Build-time adapter for Pi 1.7.0. Refuse to build when a reviewed splice changes.
// No hook is loaded for ordinary/local Pi invocations.
import { existsSync, readFileSync, symlinkSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const modules = process.argv[2];
const aiDist = ['pi-coding-agent/node_modules/@earendil-works/pi-ai/dist', 'pi-ai/dist']
    .find(path => existsSync(join(modules, path, 'compat.js')));
if (!aiDist) throw new Error('Cannot locate the Pi provider package');
function patch(file, replacements) {
    const path = join(modules, file);
    let source = readFileSync(path, 'utf8');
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
patch('pi-coding-agent/dist/core/sdk.js', [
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
patch(join(aiDist, 'api/openai-codex-responses.js'), [

    ['        try {\n            const apiKey = options?.apiKey;', `        const budget = globalThis.piBridgeBudget;
        let ticket;
        try {
            if (budget) {
                if (options?.transport !== 'sse') budget.stop('UNSUPPORTED_TRANSPORT', 1, 0);
                ticket = budget.begin(options?.signal, options?.sessionId !== budget.primary);
            }
            const apiKey = options?.apiKey;`],
    ['            const maxRetries = options?.maxRetries ?? DEFAULT_MAX_RETRIES;', `            const maxRetries = budget ? 0 : (options?.maxRetries ?? DEFAULT_MAX_RETRIES);`],
    ['                        response = await (options?.fetch ?? globalThis.fetch)(resolveCodexUrl(model.baseUrl), {', `                        const url = resolveCodexUrl(model.baseUrl);
                        if (ticket) budget.reserve(ticket, combinedSignal.signal, model, body, normalizedContext);
                        response = await (options?.fetch ?? globalThis.fetch)(url, {
                            ...(budget ? { redirect: 'error' } : {}),`],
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
patch(join(aiDist, 'api/openai-responses-shared.js'), [
    ['            const inputDetails = response.usage.input_tokens_details;', `            if (Number.isSafeInteger(response.usage.input_tokens) && response.usage.input_tokens >= 0 &&
                Number.isSafeInteger(response.usage.output_tokens) && response.usage.output_tokens >= 0) {
                globalThis.piBridgeBudget?.reported.add(output);
            }
            const inputDetails = response.usage.input_tokens_details;`],
]);
symlinkSync(join(modules, aiDist), '/opt/pi-bridge/pi-ai-dist');
