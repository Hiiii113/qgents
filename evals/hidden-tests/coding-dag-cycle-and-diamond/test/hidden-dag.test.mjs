import test from "node:test";
import assert from "node:assert/strict";
import {
    CycleError,
    findCycle,
    runFlow,
    validateGraph
} from "../src/index.mjs";

const TIMEOUT = Symbol("timeout");

function delay(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

async function runGuarded(graph, options = {}, timeoutMs = 700) {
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

function assertCycle(graph, expected) {
    assert.throws(
        () => validateGraph(graph),
        (error) => {
            assert.ok(error instanceof CycleError, "expected CycleError");
            assert.deepEqual(error.cycle, expected);
            return true;
        }
    );
    assert.deepEqual(findCycle(graph), expected);
}

test("detects a self-loop with a stable path", () => {
    assertCycle(
        {
            nodes: [
                { id: "entry", run: async () => "entry" },
                { id: "self", dependsOn: ["self"], run: async () => "self" }
            ]
        },
        ["self", "self"]
    );
});

test("detects a cycle in a disconnected component", () => {
    assertCycle(
        {
            nodes: [
                { id: "root", run: async () => "root" },
                { id: "leaf", dependsOn: ["root"], run: async () => "leaf" },
                { id: "delta", dependsOn: ["bravo"], run: async () => "delta" },
                { id: "charlie", dependsOn: ["delta"], run: async () => "charlie" },
                { id: "bravo", dependsOn: ["charlie"], run: async () => "bravo" }
            ]
        },
        ["bravo", "charlie", "delta", "bravo"]
    );
});

test("normalizes a reachable cycle to its smallest node id", () => {
    assertCycle(
        {
            nodes: [
                { id: "entry", run: async () => "entry" },
                { id: "delta", dependsOn: ["entry", "bravo"], run: async () => "delta" },
                { id: "charlie", dependsOn: ["delta"], run: async () => "charlie" },
                { id: "bravo", dependsOn: ["charlie"], run: async () => "bravo" }
            ]
        },
        ["bravo", "charlie", "delta", "bravo"]
    );
});

test("does not run any task when validation finds a cycle", async () => {
    const runs = [];
    const graph = {
        nodes: [
            { id: "a", dependsOn: ["b"], run: async () => runs.push("a") },
            { id: "b", dependsOn: ["a"], run: async () => runs.push("b") }
        ]
    };
    const controller = new AbortController();
    const abortTimer = setTimeout(() => controller.abort(), 400);
    try {
        await assert.rejects(
            () => runFlow(graph, { signal: controller.signal }),
            (error) => error instanceof CycleError
        );
    } finally {
        clearTimeout(abortTimer);
    }
    assert.deepEqual(runs, []);
});

test("all_success skips when an upstream node was skipped", async () => {
    let mergeRuns = 0;
    const result = await runGuarded(
        {
            nodes: [
                { id: "root", run: async () => "root" },
                { id: "gate", dependsOn: ["root"], when: "flags.enabled", run: async () => "gate" },
                { id: "ok", dependsOn: ["root"], run: async () => "ok" },
                {
                    id: "merge",
                    dependsOn: ["ok", "gate"],
                    joinMode: "all_success",
                    run: async () => {
                        mergeRuns += 1;
                        return "merge";
                    }
                }
            ]
        },
        { context: { flags: { enabled: false } }, maxConcurrency: 3 }
    );

    assert.equal(result.nodes.gate.status, "skipped");
    assert.equal(result.nodes.merge.status, "skipped");
    assert.equal(mergeRuns, 0);
});

test("all_done runs once skipped and failed siblings settle", async () => {
    let mergeRuns = 0;
    const result = await runGuarded(
        {
            nodes: [
                { id: "root", run: async () => "root" },
                { id: "gate", dependsOn: ["root"], when: "flags.enabled", run: async () => "gate" },
                {
                    id: "broken",
                    dependsOn: ["root"],
                    allowFailure: true,
                    run: async () => {
                        throw new Error("expected failure");
                    }
                },
                { id: "ok", dependsOn: ["root"], run: async () => "ok" },
                {
                    id: "merge",
                    dependsOn: ["ok", "gate", "broken"],
                    joinMode: "all_done",
                    run: async () => {
                        mergeRuns += 1;
                        return "merge";
                    }
                }
            ]
        },
        { context: { flags: { enabled: false } }, maxConcurrency: 3 }
    );

    assert.equal(result.nodes.gate.status, "skipped");
    assert.equal(result.nodes.broken.status, "failed");
    assert.equal(result.nodes.merge.status, "succeeded");
    assert.equal(mergeRuns, 1);
});

test("one_success triggers a single downstream run for multiple successes", async () => {
    let mergeRuns = 0;
    const result = await runGuarded(
        {
            nodes: [
                {
                    id: "left",
                    run: async () => {
                        await delay(5);
                        return "left";
                    }
                },
                {
                    id: "right",
                    run: async () => {
                        await delay(5);
                        return "right";
                    }
                },
                {
                    id: "merge",
                    dependsOn: ["left", "right"],
                    joinMode: "one_success",
                    run: async () => {
                        mergeRuns += 1;
                        await delay(40);
                        return "merge";
                    }
                }
            ]
        },
        { maxConcurrency: 3 }
    );

    assert.equal(result.nodes.merge.status, "succeeded");
    assert.equal(result.nodes.merge.attempts, 1);
    assert.equal(mergeRuns, 1);
});

test("one_success skips when every parent is skipped", async () => {
    let mergeRuns = 0;
    const result = await runGuarded(
        {
            nodes: [
                { id: "gateA", when: "flags.enabled", run: async () => "a" },
                { id: "gateB", when: "flags.enabled", run: async () => "b" },
                {
                    id: "merge",
                    dependsOn: ["gateA", "gateB"],
                    joinMode: "one_success",
                    run: async () => {
                        mergeRuns += 1;
                        return "merge";
                    }
                }
            ]
        },
        { context: { flags: { enabled: false } }, maxConcurrency: 2 }
    );

    assert.equal(result.nodes.merge.status, "skipped");
    assert.equal(mergeRuns, 0);
});

test("one_success ignores a skipped sibling while another parent succeeds", async () => {
    let mergeRuns = 0;
    const result = await runGuarded(
        {
            nodes: [
                { id: "gate", when: "flags.enabled", run: async () => "gate" },
                { id: "ok", run: async () => "ok" },
                {
                    id: "merge",
                    dependsOn: ["gate", "ok"],
                    joinMode: "one_success",
                    run: async () => {
                        mergeRuns += 1;
                        return "merge";
                    }
                }
            ]
        },
        { context: { flags: { enabled: false } }, maxConcurrency: 2 }
    );

    assert.equal(result.nodes.gate.status, "skipped");
    assert.equal(result.nodes.merge.status, "succeeded");
    assert.equal(mergeRuns, 1);
});

test("all_success treats an allowed failure as a failed parent", async () => {
    let mergeRuns = 0;
    const result = await runGuarded(
        {
            nodes: [
                {
                    id: "broken",
                    allowFailure: true,
                    run: async () => {
                        throw new Error("expected failure");
                    }
                },
                { id: "ok", run: async () => "ok" },
                {
                    id: "merge",
                    dependsOn: ["broken", "ok"],
                    joinMode: "all_success",
                    run: async () => {
                        mergeRuns += 1;
                        return "merge";
                    }
                }
            ]
        },
        { maxConcurrency: 2 }
    );

    assert.equal(result.nodes.broken.status, "failed");
    assert.equal(result.nodes.merge.status, "skipped");
    assert.equal(mergeRuns, 0);
});
