import test from "node:test";
import assert from "node:assert/strict";
import { runFlow } from "../src/index.mjs";

const TIMEOUT = Symbol("timeout");

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

async function runGuarded(graph, options, timeoutMs = 900) {
    const controller = new AbortController();
    let timer = null;
    const timeout = new Promise((resolve) => {
        timer = setTimeout(() => resolve(TIMEOUT), timeoutMs);
    });
    const run = runFlow(graph, { ...options, signal: controller.signal });
    try {
        const outcome = await Promise.race([run, timeout]);
        if (outcome === TIMEOUT) {
            controller.abort();
            await Promise.race([run.catch(() => {}), delay(40)]);
            throw new Error(`flow did not settle within ${timeoutMs}ms`);
        }
        return outcome;
    } finally {
        clearTimeout(timer);
        controller.abort();
    }
}

test("schedules ready nodes by priority, FIFO, and dependency order", async () => {
    const started = [];
    const graph = {
        nodes: [
            {
                id: "low",
                priority: 0,
                run: async () => {
                    started.push("low");
                    await delay(5);
                    return "low";
                }
            },
            {
                id: "highA",
                priority: 5,
                run: async () => {
                    started.push("highA");
                    await delay(5);
                    return "highA";
                }
            },
            {
                id: "highB",
                priority: 5,
                run: async () => {
                    started.push("highB");
                    await delay(5);
                    return "highB";
                }
            },
            {
                id: "mid",
                priority: 1,
                run: async () => {
                    started.push("mid");
                    await delay(5);
                    return "mid";
                }
            },
            {
                id: "dependent",
                priority: 100,
                dependsOn: ["low"],
                run: async () => {
                    started.push("dependent");
                    await delay(5);
                    return "dependent";
                }
            }
        ]
    };

    const result = await runGuarded(graph, { maxConcurrency: 1 });
    assert.equal(result.status, "succeeded");
    assert.deepEqual(started, ["highA", "highB", "mid", "low", "dependent"]);
});

test("retries lose priority and fresh ready nodes win the tie", async () => {
    const started = [];
    const graph = {
        nodes: [
            {
                id: "blocker",
                priority: 10,
                run: async () => {
                    started.push("blocker:0");
                    await delay(120);
                    return "blocker";
                }
            },
            {
                id: "flaky",
                priority: 3,
                retries: 2,
                backoffMs: 20,
                run: async (ctx) => {
                    started.push(`flaky:${ctx.attempt}`);
                    if (ctx.attempt < 2) {
                        throw new Error("transient");
                    }
                    return "flaky";
                }
            },
            {
                id: "producer",
                priority: 4,
                run: async () => {
                    started.push("producer:0");
                    await delay(10);
                    return "seed";
                }
            },
            {
                id: "secondBlocker",
                priority: 2,
                run: async () => {
                    started.push("secondBlocker:0");
                    await delay(60);
                    return "second";
                }
            },
            {
                id: "fresh",
                priority: 2,
                dependsOn: ["producer"],
                run: async () => {
                    started.push("fresh:0");
                    await delay(10);
                    return "fresh";
                }
            }
        ]
    };

    const result = await runGuarded(graph, { maxConcurrency: 1 }, 1000);
    assert.equal(result.status, "succeeded");
    assert.equal(result.nodes.flaky.attempts, 3);
    assert.deepEqual(started, [
        "blocker:0",
        "producer:0",
        "flaky:0",
        "secondBlocker:0",
        "fresh:0",
        "flaky:1",
        "flaky:2"
    ]);
    assert.ok(
        started.indexOf("secondBlocker:0") < started.indexOf("fresh:0"),
        "same-priority fresh work keeps declaration order"
    );
    assert.ok(
        started.indexOf("fresh:0") < started.indexOf("flaky:1"),
        "fresh work must beat an equal-priority retry"
    );
    assert.ok(
        started.indexOf("flaky:0") < started.indexOf("flaky:1"),
        "a retry cannot overtake its first attempt"
    );
});


test("defaults missing priority to zero without disturbing FIFO", async () => {
    const started = [];
    const make = (id, extra = {}) => ({
        id,
        ...extra,
        run: async () => {
            started.push(id);
            await delay(5);
            return id;
        }
    });
    const graph = {
        nodes: [make("plainA"), make("plainB"), make("elevated", { priority: 1 })]
    };

    const result = await runGuarded(graph, { maxConcurrency: 1 });
    assert.equal(result.status, "succeeded");
    assert.deepEqual(started, ["elevated", "plainA", "plainB"]);
});

test("dependencies are not bypassed by a very high priority", async () => {
    const started = [];
    const graph = {
        nodes: [
            {
                id: "parent",
                priority: 2,
                run: async () => {
                    started.push("parent");
                    await delay(20);
                    return "parent";
                }
            },
            {
                id: "urgent",
                priority: 99,
                dependsOn: ["parent"],
                run: async () => {
                    started.push("urgent");
                    return "urgent";
                }
            },
            {
                id: "ordinary",
                priority: 1,
                run: async () => {
                    started.push("ordinary");
                    await delay(5);
                    return "ordinary";
                }
            }
        ]
    };

    const result = await runGuarded(graph, { maxConcurrency: 1 });
    assert.equal(result.status, "succeeded");
    assert.deepEqual(started, ["parent", "urgent", "ordinary"]);
    assert.ok(started.indexOf("parent") < started.indexOf("urgent"));
});
