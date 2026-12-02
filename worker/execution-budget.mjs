import { createHash, createHmac, randomBytes } from 'node:crypto';

const PROBE_MILLIS = 30_000;
const PROBE_BYTES = 1024 * 1024;
const ERROR_BODY_BYTES = 8192;
const COUNTERS = ['activeMillis', 'requests', 'completed', 'compactions', 'usageSamples', 'costSamples',
    'input', 'output', 'cacheRead', 'cacheWrite', 'repairs', 'quotaRejections'];
const CODES = new Map([
    ['usage_limit_reached', 'QUOTA_EXHAUSTED'],
    ['rate_limit_exceeded', 'RATE_LIMITED'],
    ['usage_not_included', 'AUTH_OR_ENTITLEMENT'],
    ['invalid_api_key', 'AUTH_OR_ENTITLEMENT'],
    ['insufficient_quota', 'AMBIGUOUS_RATE_LIMIT'], // Cannot distinguish billing configuration from temporary exhaustion.
    ['billing_hard_limit_reached', 'BILLING_CONFIGURATION'],
    ['model_not_found', 'PROVIDER_ERROR'],
    ['context_length_exceeded', 'PROVIDER_ERROR'],
]);

// The host validates/seals provenance. Fail closed on a malformed handoff and
// project only cumulative fields: never copy old provider evidence or extras.
export function readPreviousBudget(raw) {
    if (raw === undefined) return undefined;
    if (Buffer.byteLength(raw) > 4096) throw new Error('Invalid previous coding budget');
    let value;
    try { value = JSON.parse(raw); } catch { throw new Error('Invalid previous coding budget'); }
    if (value?.version !== 1 || COUNTERS.some(key => !safeNatural(value[key])) ||
        value.completed > value.requests || value.compactions > value.requests ||
        value.usageSamples > value.completed || value.costSamples > value.completed ||
        !Number.isFinite(value.cost) || value.cost < 0 || !Array.isArray(value.warnings) ||
        !Object.hasOwn(value, 'stop') || !Object.hasOwn(value, 'providerFailure') ||
        (value.stop !== null && (typeof value.stop?.reason !== 'string' ||
            ![value.stop.observed, value.stop.limit].every(n => Number.isFinite(n) && n >= 0)))) {
        throw new Error('Invalid previous coding budget');
    }
    return {...Object.fromEntries(COUNTERS.map(key => [key, value[key]])),
        cost: value.cost, stop: value.stop === null ? null : {
            reason: value.stop.reason, observed: value.stop.observed, limit: value.stop.limit,
        }, warnings: value.warnings.filter(item => typeof item === 'string')};
}

const safeNatural = n => Number.isSafeInteger(n) && n >= 0;
const decimal = s => typeof s === 'string' && /^\d{1,16}$/.test(s) ? Number(s) : NaN;
function retryAt(error, headers, now) {
    const after = headers?.get('retry-after');
    const date = typeof after === 'string' && /^[A-Z][a-z]{2}, \d{2} [A-Z][a-z]{2} \d{4} \d{2}:\d{2}:\d{2} GMT$/.test(after)
        ? Date.parse(after) : NaN;
    const httpDate = Number.isFinite(date) && new Date(date).toUTCString() === after ? date : NaN;
    const reset = safeNatural(error?.resets_at) ? error.resets_at * 1000 : NaN;
    const relative = safeNatural(error?.resets_in_seconds) ? now + error.resets_in_seconds * 1000 : NaN;
    const candidates = [reset, relative, httpDate, now + decimal(after) * 1000,
        now + decimal(headers?.get('retry-after-ms'))];
    return Math.max(0, ...candidates.filter(n => safeNatural(n) && n > now)) || null;
}

// Never buffer an arbitrary error response or pass it to Pi's error formatter,
// which otherwise can persist the body in the assistant error message.
async function readProviderError(response) {
    const reader = response.body?.getReader();
    if (!reader) return null;
    const bytes = Buffer.alloc(ERROR_BODY_BYTES);
    let length = 0;
    try {
        while (true) {
            const {done, value} = await reader.read();
            if (done) return JSON.parse(new TextDecoder('utf-8', {fatal: true}).decode(bytes.subarray(0, length)))?.error;
            if (value.byteLength > bytes.length - length) return null;
            bytes.set(value, length);
            length += value.byteLength;
        }
    } catch { return null; }
    finally {
        void reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}

// A single trusted Pi process owns this ledger. A reservation is charged even if
// the process dies before writing to the network. The host never replays it.
export class ExecutionBudget {
    constructor(limits, { clock, wallClock = Date.now, persist, warn = () => {}, workspace = () => null, previous, durable = false, accountHash }) {
        this.limits = limits;
        this.clock = clock;
        this.wallClock = wallClock;
        this.probe = previous === undefined ? null : 'PENDING';
        this.persist = persist;
        this.warn = warn;
        this.workspace = workspace;
        this.durable = durable;
        this.accountHash = accountHash;
        this.key = randomBytes(32);
        this.history = { request: [], tool: [] };
        this.warnings = new Set(previous?.warnings ?? []);
        this.state = previous ? structuredClone(previous) : {
            activeMillis: 0, requests: 0, completed: 0, compactions: 0,
            usageSamples: 0, costSamples: 0, quotaRejections: 0, input: 0, output: 0, cacheRead: 0, cacheWrite: 0, cost: 0,
            repairs: 0, stop: null, warnings: [],
        };
        // Provider failures belong to the segment, not the cumulative balance.
        this.clearProviderEvidence();
        this.state.probeSucceeded = this.probe === null ? null : false;
        this.initialActive = this.state.activeMillis;
        this.started = this.clock();
        this.live = null;
        this.tree = null;
        this.lastBatch = null;
        this.save();
    }

    save() {
        this.state.activeMillis = Math.max(this.state.activeMillis,
            Math.min(Number.MAX_SAFE_INTEGER, this.initialActive + this.clock() - this.started));
        this.persist({...this.state});
    }

    stop(reason, observed, limit) {
        if (!this.state.stop) {
            this.state.stop = { reason, observed, limit };
            this.save();
        }
        throw new Error('pi-bridge execution stopped');
    }

    check(metric, value, limit, exhausted = value >= limit) {
        if (exhausted) this.stop(metric, value, limit);
        if (value >= 0.8 * limit && !this.warnings.has(metric)) {
            this.warnings.add(metric);
            this.state.warnings.push(metric);
            this.save();
            this.warn(metric, value, limit);
        }
    }

    checkActive() {
        this.save();
        this.check('ACTIVE_TIME', this.state.activeMillis, this.limits.activeMillis);
        if (this.probe === 'PENDING' || this.probe === 'RUNNING') {
            this.checkProbeTime();
        }
    }

    checkProbeTime() {
        const elapsed = this.clock() - this.started;
        if (this.live?.timeout?.aborted || elapsed >= PROBE_MILLIS) {
            this.stop('PROBE_TIME', Math.max(elapsed, PROBE_MILLIS), PROBE_MILLIS);
        }
    }

    begin(signal, summary) {
        if (signal?.aborted) throw new Error('Request was aborted');
        this.checkAdmission();
        if (this.live) this.stop('CONCURRENT_REQUEST', 2, 1);
        const probe = this.probe === 'PENDING';
        if (probe) {
            if (summary) this.stop('PROBE_NON_PRIMARY', 1, 0);
            this.checkActive();
            this.probe = 'RUNNING';
        }
        const ticket = { summary, sent: false, probe, bytes: 0, terminal: false, status: null };
        if (probe) ticket.timeout = AbortSignal.timeout(Math.max(1, PROBE_MILLIS - (this.clock() - this.started)));
        this.live = ticket;
        return ticket;
    }

    allowsLocalWork() {
        return (this.probe === null || this.probe === 'SUCCEEDED') &&
            !this.state.stop && this.state.providerFailure !== 'QUOTA_EXHAUSTED';
    }

    checkAdmission() {
        if (this.state.stop || this.state.providerFailure === 'QUOTA_EXHAUSTED' || this.probe === 'FAILED') {
            throw new Error('pi-bridge execution stopped');
        }
    }

    clearProviderEvidence() {
        for (const key of ['providerFailure', 'providerStatus', 'providerCode', 'providerRetryAtMillis', 'providerAttemptKind']) {
            this.state[key] = null;
        }
    }

    verifyAccount(account) {
        if (this.accountHash !== undefined && (typeof account !== 'string' ||
            createHash('sha256').update(account).digest('hex') !== this.accountHash)) {
            this.stop('CODEX_ACCOUNT_CHANGED', 1, 0);
        }
    }

    // Only the pinned Codex SSE POST invokes this, after request construction and
    // just before fetch. Neither redirects nor nested transport retries are allowed.
    reserve(ticket, signal, model, body, context) {
        if (signal?.aborted) throw new Error('Request was aborted');
        if (ticket !== this.live || ticket.sent) this.stop('CONCURRENT_REQUEST', 2, 1);
        // begin() precedes asynchronous request setup; a different stream may
        // have latched a stop while this ticket was waiting for onPayload.
        this.checkAdmission();
        this.checkActive();
        this.check('REQUESTS', this.state.requests, this.limits.requests);
        this.checkUsage();
        if (ticket.summary) {
            this.check('COMPACTIONS', this.state.compactions, this.limits.compactions);
        } else {
            this.observeTools(context.messages);
        }
        const fingerprint = this.digest([model.provider, model.id, body], true);
        this.repeated('request', fingerprint, 'REPEATED_REQUEST');
        // Workspace fingerprinting and normalization take active time too.
        if (signal?.aborted) throw new Error('Request was aborted');
        this.checkActive();
        this.clearProviderEvidence();
        this.state.requests++;
        if (ticket.summary) this.state.compactions++;
        this.save();
        ticket.sent = true;
    }

    async observeHttpResponse(ticket, response) {
        const receivedAt = this.wallClock();
        this.observeHttpError(ticket, response.status, await readProviderError(response), response.headers, receivedAt);
    }

    observeHttpError(ticket, status, error, headers, receivedAt = this.wallClock()) {
        if (ticket !== this.live || !ticket.sent) return;
        this.recordProviderFailure(ticket, status, error, headers, false, receivedAt);
    }

    observeStreamEvent(ticket, event) {
        if (event.type === 'error' || event.type === 'response.failed') {
            this.recordProviderFailure(ticket, ticket.status,
                event.type === 'error' ? event.error ?? event : event.response?.error, undefined, true);
        }
        ticket.terminal = (event.type === 'response.completed' || event.type === 'response.done') &&
            event.response?.status === 'completed' && event.response.error == null;
    }

    recordProviderFailure(ticket, status, error, headers, streamError = false, receivedAt = this.wallClock()) {
        const validStatus = Number.isInteger(status) && status >= 100 && status <= 599 ? status : null;
        // A specific code wins over an unknown generic type. Conflicting known
        // codes are ambiguous, never quota evidence. Status takes precedence
        // over body claims except for the expected 429/typed SSE failure.
        const fields = [error?.code, error?.type];
        const candidates = fields.every(value => value == null || typeof value === 'string')
            ? [...new Set(fields.filter(code => CODES.has(code)))] : [];
        const code = candidates.length === 1 ? candidates[0] : null;
        const classified = streamError || validStatus === 429 ||
            (validStatus === 400 && code === 'billing_hard_limit_reached') ? CODES.get(code) : null;
        const failure = validStatus === 401 || validStatus === 403 ? 'AUTH_OR_ENTITLEMENT'
            : validStatus === 402 ? 'BILLING_CONFIGURATION'
            : classified ?? (validStatus === 429 ? 'AMBIGUOUS_RATE_LIMIT' : 'PROVIDER_ERROR');
        this.state.providerFailure = failure;
        this.state.providerStatus = validStatus;
        this.state.providerCode = code;
        this.state.providerRetryAtMillis = retryAt(failure === 'QUOTA_EXHAUSTED' ? error : null, headers, receivedAt);
        this.state.providerAttemptKind = ticket.summary ? 'COMPACTION' : 'PRIMARY';
        this.save();
    }

    failureMessage() {
        // Preserve normal Pi overflow recovery for this explicit allowlisted
        // response only. Do not hand Pi an arbitrary body or exception string.
        if (this.state.providerStatus === 413 ||
            (this.state.providerStatus === 400 && this.state.providerCode === 'context_length_exceeded')) {
            return 'pi-bridge: context length exceeded';
        }
        return `pi-bridge: ${this.state.stop?.reason ?? this.state.providerFailure ?? 'request failed'}`;
    }

    observeProbeBytes(ticket, count) {
        this.checkProbeTime();
        ticket.bytes += count;
        if (ticket.bytes > PROBE_BYTES) this.stop('PROBE_OUTPUT', ticket.bytes, PROBE_BYTES);
    }

    finish(ticket, usage, reported, {success, interrupted = false} = {}) {
        if (ticket !== this.live) return;
        if (ticket.probe) this.probe = 'FAILED'; // Fail closed until success, limits and persistence are checked.
        this.live = null;
        if (!ticket.sent) {
            if (ticket.probe && !this.state.stop && !interrupted) this.stop('PROBE_INCOMPLETE', 1, 0);
            return;
        }
        if ((success === false || (ticket.probe && !success)) && !this.state.stop && !this.state.providerFailure) {
            this.state.providerFailure = interrupted ? 'INTERRUPTED' : 'PROVIDER_ERROR';
            this.state.providerStatus = ticket.status;
            this.state.providerAttemptKind = ticket.summary ? 'COMPACTION' : 'PRIMARY';
        }
        this.state.completed++;
        if (this.state.providerFailure === 'QUOTA_EXHAUSTED' && this.state.providerStatus === 429) this.state.quotaRejections++;
        const fields = ['input', 'output', 'cacheRead', 'cacheWrite'];
        // Codex initializes usage fields to zero before any response. Only count
        // a final snapshot when the wire stream actually supplied usage.
        const metered = reported && fields.every(k => Number.isSafeInteger(usage?.[k]) && usage[k] >= 0);
        if (metered) {
            this.state.usageSamples++;
            for (const k of fields) this.state[k] = Math.min(Number.MAX_SAFE_INTEGER, this.state[k] + usage[k]);
        }
        if (metered && Number.isFinite(usage?.cost?.total) && usage.cost.total > 0) {
            this.state.costSamples++;
            this.state.cost += usage.cost.total;
        }
        this.save();
        if (!this.state.stop) {
            if (ticket.probe && ticket.timeout.aborted) this.stop('PROBE_TIME', PROBE_MILLIS, PROBE_MILLIS);
            if (ticket.probe) this.checkProbeTime();
            this.check('ACTIVE_TIME', this.state.activeMillis, this.limits.activeMillis);
            this.checkUsage();
        }

        if (!success) return;
        if (ticket.probe && (!ticket.terminal || this.state.providerFailure)) this.stop('PROBE_INCOMPLETE', 1, 0);
        if ((ticket.probe && !metered) ||
            (this.durable && this.state.usageSamples + this.state.quotaRejections !== this.state.completed)) {
            this.stop('UNMETERED_USAGE', this.state.usageSamples + this.state.quotaRejections, this.state.completed);
        }
        if (this.state.stop || this.state.providerFailure === 'QUOTA_EXHAUSTED') {
            throw new Error('pi-bridge execution stopped');
        }
        if (ticket.probe) {
            this.state.probeSucceeded = true;
            this.save();
            this.probe = 'SUCCEEDED';
        }
    }

    checkUsage() {
        this.check('UNCACHED_TOKENS', this.state.input + this.state.output, this.limits.uncachedTokens);
        this.check('CACHED_TOKENS', this.state.cacheRead + this.state.cacheWrite, this.limits.cachedTokens);
        this.check('ESTIMATED_COST', this.state.cost, this.limits.cost);
    }

    observeTools(messages) {
        // Scan only the just-completed batch. A cap prevents large synthetic or
        // buggy batches from growing the watchdog's working set.
        const batch = [];
        let i = messages.length - 1;
        const lower = Math.max(0, i - 64);
        for (; i >= lower; i--) {
            if (messages[i].role === 'system') continue;
            if (messages[i].role !== 'toolResult') break;
            batch.push(messages[i]);
        }
        if (!batch.length) return;
        const previous = messages[i];
        // An overflow retry can replay the transcript suffix without running tools again.
        const batchId = this.digest([previous?.responseId, previous?.timestamp, batch.map(result => result.toolCallId)]);
        if (batchId !== null && batchId === this.lastBatch) return;
        this.lastBatch = batchId;
        const calls = new Map((previous?.role === 'assistant' ? previous.content : []).slice(0, 64)
            .filter(part => part.type === 'toolCall').map(part => [part.id, part]));
        const nextTree = this.workspace();
        if (nextTree !== this.tree) {
            this.tree = nextTree;
            this.history.tool.length = 0;
            if (nextTree !== null) this.history.request.length = 0;
        }
        // Count failed batches, not individual commands. A source change is
        // progress for repetition, but not proof that a repair succeeded.
        if (i >= lower || i < 0) {
            this.state.repairs = batch.every(result => result.isError === true) ? this.state.repairs + 1 : 0;
            this.check('FAILED_REPAIRS', this.state.repairs, this.limits.repairs);
        }
        if (nextTree === null) return;
        const distinct = new Set();
        for (const {toolCallId, toolName, content, isError} of batch) {
            const call = calls.get(toolCallId);
            if (call) {
                const hash = this.digest([toolName, call.arguments, content, isError]);
                if (hash !== null) distinct.add(hash);
            }
        }
        for (const hash of distinct) this.repeated('tool', hash, 'REPEATED_TOOL');
    }

    repeated(kind, hash, reason) {
        if (hash === null) return;
        const window = this.history[kind];
        window.push(hash);
        if (window.length > 128) window.shift();
        this.check(reason, window.filter(value => value === hash).length, this.limits.repeats);
    }

    digest(value, wire = false) {
        const h = createHmac('sha256', this.key);
        let left = 2 * 1024 * 1024;
        const append = (data) => {
            left -= Buffer.byteLength(data);
            if (left < 0) throw new RangeError();
            h.update(data);
        };
        const visit = (item, depth) => {
            if (depth > 64) throw new RangeError();
            if (item === null || typeof item !== 'object') {
                append(JSON.stringify(item) ?? 'null');
            } else if (Array.isArray(item)) {
                append('[');
                for (const element of item) { visit(element, depth + 1); append(','); }
                append(']');
            } else {
                append('{');
                for (const key of Object.keys(item).sort()) {
                    // Strip provider correlation IDs only from the wire envelope/item,
                    // not from tool arguments (which may have meaningful IDs).
                    if (wire && depth <= 3 && ['id', 'call_id', 'prompt_cache_key', 'previous_response_id'].includes(key)) continue;
                    append(JSON.stringify(key)); append(':'); visit(item[key], depth + 1); append(',');
                }
                append('}');
            }
        };
        try { visit(value, 0); return h.digest('hex'); }
        catch (error) { if (error instanceof RangeError) return null; throw error; }
    }
}
