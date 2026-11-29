# task-flow

Small, dependency-free workflow scheduler for Node.js 22+. The package is ESM-only
and exposes one public entry point: `src/index.mjs`.

## Running

```bash
node --test test/smoke.test.mjs
```

## Graph model

A graph is an object with a `nodes` array. Every node has:

| Field | Type | Default | Meaning |
| --- | --- | --- | --- |
| `id` | string | required | Unique node id. |
| `run` | function | required | Async task. Receives the context described below. |
| `dependsOn` | string[] | `[]` | Direct upstream node ids. |
| `params` | JSON value | `undefined` | Inputs used by the task and by checkpoint fingerprints. |
| `version` | number | `1` | Task implementation version used by checkpoint fingerprints. |
| `when` | string | `null` | Expression evaluated before the node starts. Falsy means `skipped`. |
| `joinMode` | string | `"all_success"` | How upstream terminal states decide whether this node runs. |
| `allowFailure` | boolean | `false` | A permanently failed node does not trigger fail-fast cancellation. |
| `retries` | integer | `0` | Extra attempts after the first attempt. |
| `backoffMs` | number | `0` | Base delay before the first retry; doubles after each failure. |
| `maxBackoffMs` | number | `30000` | Upper bound for the exponential backoff delay. |
| `timeoutMs` | number | `0` | Per-attempt timeout. Zero disables the timeout. |

Join modes:

- `all_success`: runs only when every upstream node is `succeeded`; otherwise the
  node becomes `skipped`.
- `all_done`: runs once every upstream node is terminal (`succeeded`, `failed` or
  `skipped`).
- `one_success`: runs at most once when at least one upstream node is `succeeded`;
  if every upstream node is terminal without a success the node becomes `skipped`.

A node that fails permanently is `failed`; a node whose condition or join rule is
not satisfied is `skipped`. `allowFailure` keeps a failed node from triggering
fail-fast cancellation but does not turn the failure into a success.

## `runFlow(graph, options)`

```js
const result = await runFlow(graph, {
    maxConcurrency: 4,
    context: { env: "prod" },
    checkpoint: previousCheckpoint,
    signal: abortController.signal,
    failFast: true,
    timers
});
```

Options:

| Option | Default | Meaning |
| --- | --- | --- |
| `maxConcurrency` | `1` | Maximum number of tasks executing at once. |
| `context` | `{}` | Values available to `when` expressions and task contexts. |
| `checkpoint` | `null` | Previously saved checkpoint object or JSON string. |
| `signal` | `null` | `AbortSignal` that cancels the flow. |
| `failFast` | `false` | Cancel sibling work and skip descendants after a required node fails permanently. |
| `timers` | global timers | Optional `{ setTimeout, clearTimeout }` implementation. Used by tests that need deterministic timer accounting. |

The task context contains `signal`, `nodeId`, `params`, `upstream` (a map from
direct upstream id to output), and `attempt` (zero-based).
`signal` is aborted when the flow is cancelled, when fail-fast fires, or when the
current attempt times out.

The returned result has this shape:

```js
{
  status: "succeeded" | "failed" | "cancelled",
  nodes: {
    [id]: {
      id,
      status: "succeeded" | "failed" | "skipped" | "cancelled",
      attempts,
      output,
      error: { name, code, message } | null,
      cached
    }
  },
  checkpoint: { version: 1, nodes: { [id]: { status, attempts, output, fingerprint, error } } },
  stats: { peakConcurrency, executions, cached, failed, skipped, cancelled }
}
```

`stats.peakConcurrency` is the observed maximum number of simultaneously running
task functions. `stats.executions` counts actual task invocations, including
retries and excluding checkpoint cache hits.

Cancelling through `options.signal` settles the run with `status: "cancelled"`;
it does not reject the returned promise.

## Checkpoint format

`checkpoint.nodes[id]` is a JSON-safe record. Successful records carry a stable
`fingerprint`:

```js
{
  status: "succeeded",
  attempts: 0,
  output: { ... },
  fingerprint: "sha256-hex"
}
```

The fingerprint covers the node's `version`, its canonicalized `params` (object
key order is irrelevant), and the fingerprints/outputs of every direct upstream
node. A changed input invalidates that node and every downstream node whose
upstream fingerprint changed. Parallel branches with unchanged inputs are served
from the checkpoint without invoking `run`.

`saveCheckpoint(checkpoint)` returns JSON text and `loadCheckpoint(value)` accepts
either the object or its JSON text. `computeFingerprint({ version, params, upstream })`
is exported for diagnostics; `upstream` is an array of
`{ id, fingerprint, output, status }` records.

## Expressions

`evaluateExpression(source, context)` and its alias `evaluate` support:

- literals: numbers, single- or double-quoted strings with `\n`, `\t`, `\r`, `\uXXXX`
  and quote escapes, `true`, `false`, `null`;
- names resolved from the context object;
- member access (`user.profile`) and computed access (`items[index]`, `map["x.y"]`);
- unary `!`, `-`, `+`;
- `*`, `/`, `%`, then `+`, `-`, then comparisons, then `==`, `!=`, then `&&`, then `||`;
- right-associative `a ? b : c ? d : e` with only the selected branch evaluated;
- `&&`, `||` and `?:` short-circuit.

Arithmetic requires finite numbers and division by zero raises `ExpressionError`.
Accessing `__proto__`, `constructor` or `prototype` raises `SecurityError`.

## Errors

`FlowError` is the base class. `CycleError` exposes `cycle`, an array that starts
with the lexicographically smallest node id in the cycle, then follows that node's
`dependsOn` entries to trace the dependency loop, and repeats the first id at the
end. `ExpressionError`, `SecurityError`, `TimeoutError` and `AbortError` extend
`FlowError`.

`validateGraph(graph)` throws `CycleError` for self-loops, cycles reachable from a
root, and cycles in disconnected components. `findCycle(graph)` returns the same
normalized path or `null`.

## Other exports

`normalizeGraph`, `topologicalOrder`, `resolveJoin`, `Scheduler`, and
`createCheckpoint` are available for callers that need lower-level access. The
`Scheduler` class accepts the same options as `runFlow` and exposes `run()`.
