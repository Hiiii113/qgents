import test from "node:test";
import assert from "node:assert/strict";
import {
    computeFingerprint,
    loadCheckpoint,
    runFlow,
    saveCheckpoint
} from "../src/index.mjs";

function emptyCounters() {
    return {
        root: 0,
        left: 0,
        right: 0,
        leftLeaf: 0,
        rightLeaf: 0,
        join: 0
    };
}

function buildGraph(counters, options = {}) {
    return {
        nodes: [
            {
                id: "root",
                version: options.rootVersion ?? 1,
                params: options.rootParams ?? { seed: 2 },
                run: async (ctx) => {
                    counters.root += 1;
                    return { value: ctx.params.seed };
                }
            },
            {
                id: "left",
                dependsOn: ["root"],
                version: options.leftVersion ?? 1,
                params: options.leftParams ?? { factor: 3, labels: { b: "two", a: "one" } },
                run: async (ctx) => {
                    counters.left += 1;
                    return ctx.upstream.root.value * ctx.params.factor;
                }
            },
            {
                id: "right",
                dependsOn: ["root"],
                version: options.rightVersion ?? 1,
                params: { label: "stable" },
                run: async (ctx) => {
                    counters.right += 1;
                    return `${ctx.params.label}:${ctx.upstream.root.value}`;
                }
            },
            {
                id: "leftLeaf",
                dependsOn: ["left"],
                params: { suffix: "!" },
                run: async (ctx) => {
                    counters.leftLeaf += 1;
                    return `${ctx.upstream.left}${ctx.params.suffix}`;
                }
            },
            {
                id: "rightLeaf",
                dependsOn: ["right"],
                params: {},
                run: async (ctx) => {
                    counters.rightLeaf += 1;
                    return ctx.upstream.right.toUpperCase();
                }
            },
            {
                id: "join",
                dependsOn: ["leftLeaf", "rightLeaf"],
                params: {},
                run: async (ctx) => {
                    counters.join += 1;
                    return `${ctx.upstream.leftLeaf}|${ctx.upstream.rightLeaf}`;
                }
            }
        ]
    };
}

function assertCounters(counters, expected) {
    assert.deepEqual(counters, expected);
}

test("reuses an unchanged checkpoint and persists stable fingerprints", async () => {
    const counters = emptyCounters();
    const first = await runFlow(buildGraph(counters), { maxConcurrency: 3 });
    assertCounters(counters, {
        root: 1,
        left: 1,
        right: 1,
        leftLeaf: 1,
        rightLeaf: 1,
        join: 1
    });
    assert.equal(first.status, "succeeded");

    const saved = loadCheckpoint(saveCheckpoint(first.checkpoint));
    for (const id of Object.keys(saved.nodes)) {
        assert.match(saved.nodes[id].fingerprint, /^[0-9a-f]{64}$/, `${id} fingerprint`);
    }

    const reordered = emptyCounters();
    const second = await runFlow(
        buildGraph(reordered, {
            leftParams: { labels: { a: "one", b: "two" }, factor: 3 }
        }),
        { checkpoint: saved, maxConcurrency: 3 }
    );
    assertCounters(reordered, {
        root: 0,
        left: 0,
        right: 0,
        leftLeaf: 0,
        rightLeaf: 0,
        join: 0
    });
    assert.equal(second.stats.executions, 0);
    assert.equal(second.stats.cached, 6);
    for (const id of Object.keys(saved.nodes)) {
        assert.equal(second.nodes[id].cached, true, `${id} cached`);
        assert.equal(second.checkpoint.nodes[id].fingerprint, saved.nodes[id].fingerprint);
    }
    assert.equal(second.nodes.join.output, first.nodes.join.output);
});

test("fingerprints ignore object key order but react to every input", () => {
    const base = computeFingerprint({
        version: 1,
        params: { a: 1, b: { c: 2, d: 3 } },
        upstream: [{ id: "z", fingerprint: "feed", output: { y: 2, x: 1 } }]
    });
    const reordered = computeFingerprint({
        params: { b: { d: 3, c: 2 }, a: 1 },
        upstream: [{ output: { x: 1, y: 2 }, fingerprint: "feed", id: "z" }],
        version: 1
    });
    assert.equal(base, reordered);
    assert.notEqual(base, computeFingerprint({ version: 2, params: { a: 1, b: { c: 2, d: 3 } }, upstream: [{ id: "z", fingerprint: "feed", output: { y: 2, x: 1 } }] }));
    assert.notEqual(base, computeFingerprint({ version: 1, params: { a: 9, b: { c: 2, d: 3 } }, upstream: [{ id: "z", fingerprint: "feed", output: { y: 2, x: 1 } }] }));
    assert.notEqual(base, computeFingerprint({ version: 1, params: { a: 1, b: { c: 2, d: 3 } }, upstream: [{ id: "z", fingerprint: "beef", output: { y: 2, x: 1 } }] }));
    assert.notEqual(base, computeFingerprint({ version: 1, params: { a: 1, b: { c: 2, d: 3 } }, upstream: [{ id: "z", fingerprint: "feed", output: { y: 2, x: 9 } }] }));
});

test("changed params rerun the node and its descendants only", async () => {
    const counters = emptyCounters();
    const first = await runFlow(buildGraph(counters), { maxConcurrency: 3 });
    const previous = loadCheckpoint(saveCheckpoint(first.checkpoint));

    const changedCounters = emptyCounters();
    const changed = await runFlow(
        buildGraph(changedCounters, {
            leftParams: { factor: 4, labels: { a: "one", b: "two" } }
        }),
        { checkpoint: previous, maxConcurrency: 3 }
    );

    assertCounters(changedCounters, {
        root: 0,
        left: 1,
        right: 0,
        leftLeaf: 1,
        rightLeaf: 0,
        join: 1
    });
    assert.equal(changed.nodes.root.cached, true);
    assert.equal(changed.nodes.right.cached, true);
    assert.equal(changed.nodes.rightLeaf.cached, true);
    assert.equal(changed.nodes.left.cached, false);
    assert.equal(changed.nodes.left.attempts, 1);
    assert.equal(changed.nodes.leftLeaf.attempts, 1);
    assert.equal(changed.nodes.join.attempts, 1);
    assert.notEqual(changed.checkpoint.nodes.left.fingerprint, previous.nodes.left.fingerprint);
    assert.notEqual(changed.checkpoint.nodes.leftLeaf.fingerprint, previous.nodes.leftLeaf.fingerprint);
    assert.notEqual(changed.checkpoint.nodes.join.fingerprint, previous.nodes.join.fingerprint);
    assert.equal(changed.checkpoint.nodes.right.fingerprint, previous.nodes.right.fingerprint);
    assert.equal(changed.checkpoint.nodes.rightLeaf.fingerprint, previous.nodes.rightLeaf.fingerprint);
    assert.equal(changed.nodes.join.output, "8!|STABLE:2");
});

test("updated checkpoints are reusable after an invalidation", async () => {
    const counters = emptyCounters();
    const first = await runFlow(buildGraph(counters), { maxConcurrency: 3 });
    const changed = await runFlow(
        buildGraph(emptyCounters(), {
            leftParams: { factor: 4, labels: { a: "one", b: "two" } }
        }),
        { checkpoint: first.checkpoint, maxConcurrency: 3 }
    );
    const updated = loadCheckpoint(saveCheckpoint(changed.checkpoint));

    const stableCounters = emptyCounters();
    const stable = await runFlow(
        buildGraph(stableCounters, {
            leftParams: { factor: 4, labels: { b: "two", a: "one" } }
        }),
        { checkpoint: updated, maxConcurrency: 3 }
    );
    assertCounters(stableCounters, {
        root: 0,
        left: 0,
        right: 0,
        leftLeaf: 0,
        rightLeaf: 0,
        join: 0
    });
    assert.equal(stable.stats.executions, 0);
});

test("version changes and upstream output changes invalidate recursively", async () => {
    const first = await runFlow(buildGraph(emptyCounters()), { maxConcurrency: 3 });
    const changed = await runFlow(
        buildGraph(emptyCounters(), {
            leftParams: { factor: 4, labels: { a: "one", b: "two" } }
        }),
        { checkpoint: first.checkpoint, maxConcurrency: 3 }
    );

    const versionCounters = emptyCounters();
    const versioned = await runFlow(
        buildGraph(versionCounters, {
            leftParams: { factor: 4, labels: { a: "one", b: "two" } },
            rightVersion: 2
        }),
        { checkpoint: changed.checkpoint, maxConcurrency: 3 }
    );
    assertCounters(versionCounters, {
        root: 0,
        left: 0,
        right: 1,
        leftLeaf: 0,
        rightLeaf: 1,
        join: 1
    });
    assert.equal(versioned.nodes.right.attempts, 1);
    assert.equal(versioned.nodes.join.attempts, 1);

    const rootCounters = emptyCounters();
    const rooted = await runFlow(
        buildGraph(rootCounters, {
            leftParams: { factor: 4, labels: { a: "one", b: "two" } },
            rightVersion: 2,
            rootParams: { seed: 5 }
        }),
        { checkpoint: versioned.checkpoint, maxConcurrency: 3 }
    );
    assertCounters(rootCounters, {
        root: 1,
        left: 1,
        right: 1,
        leftLeaf: 1,
        rightLeaf: 1,
        join: 1
    });
    assert.equal(rooted.nodes.join.output, "20!|STABLE:5");
});
