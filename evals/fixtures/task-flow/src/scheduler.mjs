import { FlowError, TimeoutError } from "./errors.mjs";
import { resolveJoin, validateGraph } from "./dag.mjs";
import { evaluateExpression } from "./expr.mjs";
import { loadCheckpoint } from "./checkpoint.mjs";

const TERMINAL = new Set(["succeeded", "failed", "skipped", "cancelled"]);

function serializeError(error) {
    if (!error) {
        return null;
    }
    return {
        name: error.name ?? "Error",
        code: error.code ?? null,
        message: error.message ?? String(error)
    };
}

export class Scheduler {
    constructor(graph, options = {}) {
        this.graph = validateGraph(graph);
        this.options = options;
        this.context = options.context ?? {};
        this.maxConcurrency =
            Number.isInteger(options.maxConcurrency) && options.maxConcurrency > 0
                ? options.maxConcurrency
                : 1;
        this.failFast = options.failFast === true;
        this.timers = options.timers ?? {
            setTimeout: (callback, ms) => setTimeout(callback, ms),
            clearTimeout: (handle) => clearTimeout(handle)
        };
        this.signal = options.signal ?? null;
        this.states = new Map();
        for (const spec of this.graph.nodes) {
            this.states.set(spec.id, {
                spec,
                status: "pending",
                attempts: 0,
                output: undefined,
                error: null,
                cached: false
            });
        }
        this.ready = [];
        this.active = 0;
        this.peak = 0;
        this.executions = 0;
        this.aborted = false;
        this.finished = false;
        this.promise = new Promise((resolve) => {
            this.resolveResult = resolve;
        });
        this.onAbort = () => {
            this.aborted = true;
            this.markPendingCancelled();
            this.maybeFinish();
        };
        if (this.signal) {
            if (this.signal.aborted) {
                this.onAbort();
            } else {
                this.signal.addEventListener("abort", this.onAbort, { once: true });
            }
        }
    }

    async run() {
        this.loadCheckpoint();
        for (const state of this.states.values()) {
            if (state.spec.dependsOn.length === 0) {
                this.enqueue(state);
            }
        }
        for (const state of this.states.values()) {
            if (state.cached) {
                this.notifyChildren(state);
            }
        }
        this.pump();
        this.maybeFinish();
        return this.promise;
    }

    loadCheckpoint() {
        const checkpoint = loadCheckpoint(this.options.checkpoint);
        if (!checkpoint || !checkpoint.nodes) {
            return;
        }
        for (const state of this.states.values()) {
            const entry = checkpoint.nodes[state.spec.id];
            if (!entry || entry.status !== "succeeded") {
                continue;
            }
            state.status = "succeeded";
            state.cached = true;
            state.output = entry.output;
            state.attempts = 0;
        }
    }

    enqueue(state) {
        if (state.status === "succeeded" && state.cached) {
            return;
        }
        if (state.spec.when !== null && state.spec.when !== undefined) {
            let allowed;
            try {
                allowed = evaluateExpression(state.spec.when, {
                    ...this.context,
                    upstream: this.upstreamOutputs(state),
                    nodeId: state.spec.id
                });
            } catch (error) {
                state.status = "failed";
                state.error = error;
                this.notifyChildren(state);
                return;
            }
            if (!allowed) {
                this.skip(state);
                return;
            }
        }
        state.status = "ready";
        this.ready.push(state.spec.id);
        this.pump();
    }

    skip(state) {
        if (TERMINAL.has(state.status)) {
            return;
        }
        state.status = "skipped";
        this.notifyChildren(state);
    }

    notifyChildren(state) {
        for (const childId of this.graph.children.get(state.spec.id) ?? []) {
            const child = this.states.get(childId);
            if (!child || TERMINAL.has(child.status)) {
                continue;
            }
            const parentStates = child.spec.dependsOn.map((id) => this.states.get(id));
            const decision = resolveJoin(child.spec, parentStates);
            if (decision === "run") {
                this.enqueue(child);
            } else if (decision === "skip") {
                this.skip(child);
            }
        }
        this.pump();
    }

    upstreamOutputs(state) {
        const outputs = {};
        for (const id of state.spec.dependsOn) {
            outputs[id] = this.states.get(id).output ?? null;
        }
        return outputs;
    }

    pump() {
        if (this.finished) {
            return;
        }
        while (this.active < this.maxConcurrency && this.ready.length > 0) {
            const id = this.ready.shift();
            const state = this.states.get(id);
            if (!state) {
                continue;
            }
            this.runNode(state);
        }
        this.maybeFinish();
    }

    async runNode(state) {
        state.attempts += 1;
        state.status = "running";
        this.executions += 1;
        this.active += 1;
        this.peak = Math.max(this.peak, this.active);
        try {
            state.output = await this.withTimeout(state);
            state.status = "succeeded";
            state.error = null;
            this.active -= 1;
            this.notifyChildren(state);
            return;
        } catch (error) {
            state.error = error;
            if (error && error.name === "TimeoutError") {
                state.status = "failed";
                this.notifyChildren(state);
                return;
            }
            if (this.aborted) {
                state.status = "cancelled";
                this.active -= 1;
                this.maybeFinish();
                return;
            }
            if (state.attempts <= state.spec.retries) {
                await this.sleep(state.spec.backoffMs * 2 ** (state.attempts - 1));
                return this.runNode(state);
            }
            state.status = "failed";
            this.active -= 1;
            this.notifyChildren(state);
        }
    }

    withTimeout(state) {
        const attempt = state.attempts - 1;
        const runPromise = Promise.resolve().then(() =>
            state.spec.run({
                ...this.context,
                signal: this.signal,
                nodeId: state.spec.id,
                params: state.spec.params,
                upstream: this.upstreamOutputs(state),
                attempt,
                effectivePriority: state.spec.priority
            })
        );
        if (state.spec.timeoutMs <= 0) {
            return runPromise;
        }
        return new Promise((resolve, reject) => {
            let settled = false;
            const handle = this.timers.setTimeout(() => {
                if (settled) {
                    return;
                }
                settled = true;
                reject(new TimeoutError(`node ${state.spec.id} timed out`));
            }, state.spec.timeoutMs);
            runPromise.then(
                (value) => {
                    if (settled) {
                        return;
                    }
                    settled = true;
                    this.timers.clearTimeout(handle);
                    resolve(value);
                },
                (error) => {
                    if (settled) {
                        return;
                    }
                    settled = true;
                    this.timers.clearTimeout(handle);
                    reject(error);
                }
            );
        });
    }

    sleep(ms) {
        return new Promise((resolve) => {
            this.timers.setTimeout(resolve, ms);
        });
    }

    markPendingCancelled() {
        this.ready = [];
        for (const state of this.states.values()) {
            if (
                state.status === "pending" ||
                state.status === "ready" ||
                state.status === "waiting" ||
                state.status === "queued"
            ) {
                state.status = "cancelled";
            }
        }
    }

    maybeFinish() {
        if (this.finished) {
            return;
        }
        const allTerminal = [...this.states.values()].every((state) => TERMINAL.has(state.status));
        if (!allTerminal || this.active > 0) {
            return;
        }
        this.finished = true;
        if (this.signal) {
            this.signal.removeEventListener("abort", this.onAbort);
        }
        this.resolveResult(this.buildResult());
    }

    buildResult() {
        const nodes = {};
        const checkpointNodes = {};
        let failed = 0;
        let skipped = 0;
        let cancelled = 0;
        let cached = 0;
        for (const state of this.states.values()) {
            const error = serializeError(state.error);
            nodes[state.spec.id] = {
                id: state.spec.id,
                status: state.status,
                attempts: state.attempts,
                output: state.output ?? null,
                error,
                cached: state.cached
            };
            if (state.status === "failed") failed += 1;
            if (state.status === "skipped") skipped += 1;
            if (state.status === "cancelled") cancelled += 1;
            if (state.cached) cached += 1;
            checkpointNodes[state.spec.id] = {
                status: state.status,
                attempts: state.attempts,
                output: state.output ?? null
            };
        }
        let status = "succeeded";
        if (this.aborted) {
            status = "cancelled";
        } else if (failed > 0) {
            status = "failed";
        }
        return {
            status,
            nodes,
            checkpoint: { version: 1, nodes: checkpointNodes },
            stats: {
                peakConcurrency: this.peak,
                executions: this.executions,
                cached,
                failed,
                skipped,
                cancelled
            }
        };
    }
}

export async function runFlow(graph, options = {}) {
    return new Scheduler(graph, options).run();
}
