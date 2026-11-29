import test from "node:test";
import assert from "node:assert/strict";
import {
    ExpressionError,
    SecurityError,
    evaluateExpression
} from "../src/index.mjs";

test("honours arithmetic, comparison and logical precedence", () => {
    assert.equal(evaluateExpression("1 + 2 * 3", {}), 7);
    assert.equal(evaluateExpression("2 * 3 + 4 * 5", {}), 26);
    assert.equal(evaluateExpression("10 - 3 - 2", {}), 5);
    assert.equal(evaluateExpression("20 / 4 / 5", {}), 1);
    assert.equal(evaluateExpression("-2 * 3", {}), -6);
    assert.equal(evaluateExpression("!true || true && false", {}), false);
    assert.equal(evaluateExpression("true || false && false", {}), true);
    assert.equal(evaluateExpression("1 + 2 < 4 && 3 * 2 == 6", {}), true);
    assert.equal(evaluateExpression("1 + 2 == 3 ? 10 : 20", {}), 10);
});

test("parses nested ternaries from right to left", () => {
    assert.equal(evaluateExpression("ready ? 'B' : ready ? 'D' : 'E'", { ready: true }), "B");
    assert.equal(evaluateExpression("ready ? 'B' : ready ? 'D' : 'E'", { ready: false }), "E");
    assert.equal(evaluateExpression("ready ? 'B' : alt ? 'D' : 'E'", { ready: false, alt: true }), "D");
    assert.equal(evaluateExpression("a ? b : c ? d : e", { a: false, b: "B", c: true, d: "D", e: "E" }), "D");
});

test("short-circuits without reading the unused branch", () => {
    assert.equal(evaluateExpression("false && missing.deep", {}), false);
    assert.equal(evaluateExpression("true || missing.deep", {}), true);
    assert.equal(evaluateExpression("true ? 'ok' : missing.deep", {}), "ok");
    assert.equal(evaluateExpression("0 || 5", {}), 5);
    assert.equal(evaluateExpression("'x' && 7", {}), 7);
    assert.equal(evaluateExpression("0 && 7", {}), 0);

    const guarded = {};
    Object.defineProperty(guarded, "explosive", {
        enumerable: true,
        get() {
            throw new Error("unused branch was read");
        }
    });
    assert.equal(evaluateExpression("false && explosive", guarded), false);
    assert.equal(evaluateExpression("true || explosive", guarded), true);
    assert.equal(evaluateExpression("true ? 1 : explosive", guarded), 1);
});

test("reads nested members, computed indexes and escaped strings", () => {
    const context = {
        user: {
            items: [{ tags: { "x.y": "tag-value" }, score: 8 }]
        },
        matrix: [
            [1, 2],
            [3, 4]
        ],
        row: 1,
        col: 0,
        key: "alpha",
        object: { alpha: 11, "a.b": 12 },
        groups: [{ members: [{ name: "ada" }, { name: "lin" }] }]
    };
    assert.equal(evaluateExpression("user.items[0].tags['x.y']", context), "tag-value");
    assert.equal(evaluateExpression("user.items[0].score - matrix[row][col]", context), 5);
    assert.equal(evaluateExpression("object[key]", context), 11);
    assert.equal(evaluateExpression("object['a.b']", context), 12);
    assert.equal(evaluateExpression("groups[0].members[1].name", context), "lin");
    assert.equal(evaluateExpression('"a\\"b"', {}), 'a"b');
    assert.equal(evaluateExpression("'it\\'s'", {}), "it's");
    assert.equal(evaluateExpression('"\\u0041\\u0042"', {}), "AB");
    assert.equal(evaluateExpression('"line\\nnext"', {}), "line\nnext");
});

test("rejects prototype access with SecurityError", () => {
    const context = { user: { name: "ada" } };
    for (const source of [
        "user.__proto__",
        "user.constructor",
        "user['prototype']",
        "user[key]",
        "__proto__",
        "true && user.constructor",
        "user['__pro' + 'to__']"
    ]) {
        assert.throws(
            () => evaluateExpression(source, { ...context, key: "constructor" }),
            (error) => error instanceof SecurityError,
            source
        );
    }
    assert.equal(evaluateExpression("false && user.constructor", context), false);
});

test("rejects invalid arithmetic and unknown identifiers", () => {
    assert.throws(() => evaluateExpression("1 / 0", {}), (error) => error instanceof ExpressionError);
    assert.throws(() => evaluateExpression("1 % 0", {}), (error) => error instanceof ExpressionError);
    assert.throws(() => evaluateExpression("missing.deep", {}), (error) => error instanceof ExpressionError);
    assert.equal(evaluateExpression("false && 1 / 0 > 0", {}), false);
    assert.equal(evaluateExpression("true ? 5 : 1 / 0", {}), 5);
});
