import test from "node:test";
import assert from "node:assert/strict";
import { runFlow } from "../src/index.mjs";

const TIMEOUT = Symbol("timeout");

function delay(ms, signal) {
    return new Promise((resolve, reject) => {
        if (signal?.aborted) {
            reject(new Error("aborted"));
            return;
        }
        let timer = null;
        const onAbort = () => {
            clearTimeout(timer);
            signal?.removeEventListener("abort", onAbort);
            reject(new Error("aborted"));
        };
        timer = setTimeout(() => {
            signal?.removeEventListener("abort", onAbort);
            resolve();
        }, ms);
        signal?.addEventListener("abort", onAbort, { once: true });
    });
}

function watchdog(ms) {
    let timer = null;
    const promise = new Promise((resolve) => {
        timer = setTimeout(() => resolve(TIMEOUT), ms);
    });
    return {
        promise,
        cancel() {
            if (timer !== null) {
                clearTimeout(timer);
                timer = null;
            }
        }
    };
}

function trackedTimers() {
    const active = new Map();
    return {
        timers: {
            setTimeout(callback, ms) {
                const handle = setTimeout(() => {
                    active.delete(handle);
                    callback();
                }, ms);
                active.set(handle, callback);
                return handle;
            },
            clearTimeout(handle) {
                clearTimeout(handle);
                active.delete(handle);
            }
        },
        activeCount() {
            return active.size;
        },
        clearAll() {
            for (const handle of active.keys()) {
                clearTimeout(handle);
            }
            active.clear();
        }
    };
}

async function runGuarded(factory, timeoutMs) {
    const controller = new AbortController();
    const guard = watchdog(timeoutMs);
    const run = factory(controller.signal);
    try {
        const outcome = await Promise.race([run, guard.promise]);
        if (outcome === TIMEOUT) {
            controller.abort();
            const drain = watchdog(40);
            await Promise.race([run.catch(() => {}), drain.promise]);
            drain.cancel();
            throw new Error(`flow did not settle within ${timeoutMs}ms`);
        }
        return outcome;
    } finally {
        guard.cancel();
        controller.abort();
    }
}

test("respects maxConcurrency and still runs tasks in parallel", async () => {
    let running = 0;
    let peak = 0;
    const nodes = Array.from({ length: 8 }, (_, index) => ({
        id: `task-${index}`,
        run: async () => {
            running += 1;
            peak = Math.max(peak, running);
            await delay(60);
            running -= 1;
            return index;
        }
    }));

    const result = await runFlow({ nodes }, { maxConcurrency: 3, context: {} });
    assert.equal(result.status, "succeeded");
    assert.ok(peak <= 3, `peak ${peak} must not exceed maxConcurrency 3`);
    assert.ok(peak >= 2, `peak ${peak} shows the scheduler is serializing work`);
    assert.equal(result.stats.peakConcurrency, peak);
    assert.equal(result.stats.executions, 8);
});

test("retry paths still run parallel work and keep sampled peak bounded", async () => {
    let running = 0;
    let peak = 0;
    const nodes = Array.from({ length: 6 }, (_, index) => ({
        id: `retry-${index}`,
        retries: 1,
        backoffMs: 10,
        run: async (ctx) => {
            running += 1;
            peak = Math.max(peak, running);
            await delay(10);
            running -= 1;
            if (ctx.attempt === 0) {
                throw new Error("transient");
            }
            return index;
        }
    }));

    const result = await runGuarded(
        (signal) => runFlow({ nodes }, { maxConcurrency: 2, signal }),
        1500
    );
    assert.equal(result.status, "succeeded");
    assert.ok(peak >= 2, `peak ${peak} shows retries are serialized`);
    assert.ok(peak <= 2, `peak ${peak} exceeded maxConcurrency 2`);
    assert.equal(result.stats.peakConcurrency, peak);
    assert.equal(result.stats.executions, 12);
    for (const node of Object.values(result.nodes)) {
        assert.equal(node.attempts, 2);
    }
});

test("abort interrupts exponential backoff and clears its timer", async () => {
    const tracked = trackedTimers();
    const controller = new AbortController();
    let runs = 0;
    const graph = {
        nodes: [
            {
                id: "flaky",
                retries: 1,
                backoffMs: 5000,
                run: async () => {
                    runs += 1;
                    throw new Error("transient");
                }
            }
        ]
    };
    const raceGuard = watchdog(400);

    try {
        const startedAt = Date.now();
        const run = runFlow(graph, { signal: controller.signal, timers: tracked.timers });
        await delay(50);
        controller.abort();
        const outcome = await Promise.race([run, raceGuard.promise]);
        const elapsed = Date.now() - startedAt;
        const remainingTimers = tracked.activeCount();

        assert.notEqual(outcome, TIMEOUT, "abort must not wait for the full backoff");
        assert.ok(elapsed < 250, `cancellation took ${elapsed}ms`);
        assert.equal(remainingTimers, 0, "backoff timer was not cleared");
        assert.equal(outcome.status, "cancelled");
        assert.equal(runs, 1);
    } finally {
        raceGuard.cancel();
        tracked.clearAll();
    }
});

test("a timed out attempt releases its concurrency slot", async () => {
    const tracked = trackedTimers();
    let release = null;
    const never = new Promise((resolve) => {
        release = resolve;
    });
    const graph = {
        nodes: [
            {
                id: "stuck",
                timeoutMs: 30,
                run: async () => never
            },
            {
                id: "quick",
                run: async () => "quick"
            }
        ]
    };

    try {
        const outcome = await runGuarded(
            (signal) => runFlow(graph, { maxConcurrency: 1, signal, timers: tracked.timers }),
            600
        );
        assert.equal(outcome.nodes.stuck.status, "failed");
        assert.equal(outcome.nodes.quick.status, "succeeded");
        assert.equal(outcome.nodes.quick.attempts, 1);
        assert.equal(outcome.stats.executions, 2);
        assert.ok(outcome.stats.peakConcurrency <= 1);
    } finally {
        tracked.clearAll();
        if (release) release();
    }
});

test("timeout paths still overlap a peer without exceeding the limit", async () => {
    let running = 0;
    let peak = 0;
    const graph = {
        nodes: [
            {
                id: "stuck",
                timeoutMs: 30,
                run: async () => {
                    running += 1;
                    peak = Math.max(peak, running);
                    await new Promise(() => {});
                }
            },
            {
                id: "peer",
                run: async () => {
                    running += 1;
                    peak = Math.max(peak, running);
                    await delay(60);
                    running -= 1;
                    return "peer";
                }
            }
        ]
    };

    const result = await runGuarded(
        (signal) => runFlow(graph, { maxConcurrency: 2, signal }),
        900
    );
    assert.equal(result.nodes.stuck.status, "failed");
    assert.equal(result.nodes.peer.status, "succeeded");
    assert.ok(peak >= 2, `peak ${peak} shows timeout work is serialized`);
    assert.ok(peak <= 2, `peak ${peak} exceeded maxConcurrency 2`);
    assert.equal(result.stats.peakConcurrency, 2);
});

test("failFast cancels siblings and skips downstream nodes", async () => {
    let siblingAborted = false;
    let siblingRuns = 0;
    let downstreamRuns = 0;
    const graph = {
        nodes: [
            {
                id: "required",
                retries: 1,
                backoffMs: 10,
                run: async () => {
                    throw new Error("boom");
                }
            },
            {
                id: "sibling",
                run: async (ctx) => {
                    siblingRuns += 1;
                    ctx.signal.addEventListener("abort", () => {
                        siblingAborted = true;
                    });
                    await delay(400, ctx.signal);
                    return "slow";
                }
            },
            {
                id: "after",
                dependsOn: ["required"],
                run: async () => {
                    downstreamRuns += 1;
                    return "after";
                }
            }
        ]
    };

    const result = await runGuarded(
        (signal) => runFlow(graph, { maxConcurrency: 2, failFast: true, signal }),
        1200
    );
    assert.equal(result.status, "failed");
    assert.equal(result.nodes.required.status, "failed");
    assert.equal(siblingAborted, true);
    assert.notEqual(result.nodes.sibling.status, "succeeded");
    assert.equal(result.nodes.after.status, "skipped");
    assert.equal(downstreamRuns, 0);
    assert.equal(siblingRuns, 1);
});
