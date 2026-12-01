import { createHmac, randomBytes } from 'node:crypto';

// A single trusted Pi process owns this ledger. A reservation is charged even if
// the process dies before writing to the network. The host never replays it.
export class ExecutionBudget {
    constructor(limits, { clock, persist, warn = () => {}, workspace = () => null, previous }) {
        this.limits = limits;
        this.clock = clock;
        this.persist = persist;
        this.warn = warn;
        this.workspace = workspace;
        this.key = randomBytes(32);
        this.history = { request: [], tool: [] };
        this.warnings = new Set(previous?.warnings ?? []);
        this.state = previous ? structuredClone(previous) : {
            activeMillis: 0, requests: 0, completed: 0, compactions: 0,
            usageSamples: 0, costSamples: 0, input: 0, output: 0, cacheRead: 0, cacheWrite: 0, cost: 0,
            repairs: 0, stop: null, warnings: [],
        };
        // Provider failures belong to the segment, not the cumulative balance.
        this.state.providerFailure = null;
        this.initialActive = this.state.activeMillis;
        this.started = this.clock();
        this.live = null;
        this.tree = null;
        this.lastBatch = null;
        this.save();
    }

    save() {
        this.state.activeMillis = Math.max(this.state.activeMillis, this.initialActive + this.clock() - this.started);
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
    }

    begin(signal, summary) {
        if (signal?.aborted) throw new Error('Request was aborted');
        this.checkAdmission();
        if (this.live) this.stop('CONCURRENT_REQUEST', 2, 1);
        const ticket = { summary, sent: false };
        this.live = ticket;
        return ticket;
    }

    checkAdmission() {
        if (this.state.stop || this.state.providerFailure === 'QUOTA_EXHAUSTED') {
            throw new Error('pi-bridge execution stopped');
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
        ticket.sent = true;
        this.state.providerFailure = null;
        this.state.requests++;
        if (ticket.summary) this.state.compactions++;
        this.save();
    }

    observeHttpError(ticket, status, text) {
        if (ticket !== this.live || !ticket.sent || status !== 429) return;
        let error;
        if (text.length <= 8192) {
            try { error = JSON.parse(text)?.error; } catch { /* No trustworthy provider code. */ }
        }
        // Pi's user-facing message also calls generic 429s a usage limit.
        // Never use that message, arbitrary text, or rate_limit_exceeded as quota evidence.
        this.state.providerFailure = error?.type === 'usage_limit_reached' || error?.code === 'usage_limit_reached'
            ? 'QUOTA_EXHAUSTED' : 'RATE_LIMITED';
        this.save();
    }

    finish(ticket, usage, reported) {
        if (ticket !== this.live) return;
        this.live = null;
        if (!ticket.sent) return;
        this.state.completed++;
        const fields = ['input', 'output', 'cacheRead', 'cacheWrite'];
        // Codex initializes usage fields to zero before any response. Only count
        // a final snapshot when the wire stream actually supplied usage.
        if (reported && fields.every(k => Number.isSafeInteger(usage?.[k]) && usage[k] >= 0)) {
            this.state.usageSamples++;
            for (const k of fields) this.state[k] = Math.min(Number.MAX_SAFE_INTEGER, this.state[k] + usage[k]);
        }
        if (reported && Number.isFinite(usage?.cost?.total) && usage.cost.total > 0) {
            this.state.costSamples++;
            this.state.cost += usage.cost.total;
        }
        this.save();
        if (!this.state.stop) this.checkUsage();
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
