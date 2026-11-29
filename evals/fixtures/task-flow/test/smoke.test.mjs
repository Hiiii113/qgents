import test from "node:test";
import assert from "node:assert/strict";
import {
    evaluateExpression,
    loadCheckpoint,
    runFlow,
    saveCheckpoint,
    validateGraph
} from "../src/index.mjs";

test("runs a linear DAG in dependency order", async () => {
    const order = [];
    const result = await runFlow(
        {
            nodes: [
                {
                    id: "prepare",
                    params: { seed: 3 },
                    run: async (ctx) => {
                        order.push(ctx.nodeId);
                        return { seed: ctx.params.seed };
                    }
                },
                {
                    id: "build",
                    dependsOn: ["prepare"],
                    run: async (ctx) => {
                        order.push(ctx.nodeId);
                        return ctx.upstream.prepare.seed + 1;
                    }
                },
                {
                    id: "publish",
                    dependsOn: ["build"],
                    run: async (ctx) => {
                        order.push(ctx.nodeId);
                        return ctx.upstream.build * 2;
                    }
                }
            ]
        },
        { maxConcurrency: 2 }
    );

    assert.equal(result.status, "succeeded");
    assert.deepEqual(order, ["prepare", "build", "publish"]);
    assert.equal(result.nodes.publish.output, 8);
    assert.equal(result.nodes.publish.attempts, 1);
});

test("evaluates parameters and simple conditions", () => {
    assert.equal(evaluateExpression("price * quantity", { price: 12, quantity: 3 }), 36);
    assert.equal(
        evaluateExpression('user.active && user.role == "admin"', {
            user: { active: true, role: "admin" }
        }),
        true
    );
    assert.equal(evaluateExpression("missing ? 1 : 2", { missing: false }), 2);
});

test("saves and restores a completed checkpoint", async () => {
    const buildGraph = (runs) => ({
        nodes: [
            {
                id: "load",
                params: { key: "orders" },
                run: async () => {
                    runs.push("load");
                    return { rows: 4 };
                }
            },
            {
                id: "shape",
                dependsOn: ["load"],
                run: async (ctx) => {
                    runs.push("shape");
                    return ctx.upstream.load.rows * 10;
                }
            }
        ]
    });

    const firstRuns = [];
    const first = await runFlow(buildGraph(firstRuns));
    assert.equal(first.status, "succeeded");
    assert.deepEqual(firstRuns, ["load", "shape"]);

    const restored = loadCheckpoint(saveCheckpoint(first.checkpoint));
    const secondRuns = [];
    const second = await runFlow(buildGraph(secondRuns), { checkpoint: restored });
    assert.equal(second.status, "succeeded");
    assert.deepEqual(secondRuns, []);
    assert.equal(second.nodes.load.cached, true);
    assert.equal(second.nodes.shape.output, 40);
});

test("accepts a validated graph without duplicate ids", () => {
    const normalized = validateGraph({
        nodes: [{ id: "only", run: async () => "ok" }]
    });
    assert.equal(normalized.byId.has("only"), true);
});
