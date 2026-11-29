import { CycleError, FlowError } from "./errors.mjs";

const JOIN_MODES = new Set(["all_success", "all_done", "one_success"]);
const TERMINAL = new Set(["succeeded", "failed", "skipped", "cancelled"]);

export function normalizeGraph(graph) {
    if (graph === null || typeof graph !== "object" || !Array.isArray(graph.nodes)) {
        throw new FlowError("graph.nodes must be an array");
    }
    const nodes = graph.nodes.map((candidate, index) => {
        if (candidate === null || typeof candidate !== "object") {
            throw new FlowError("graph node must be an object");
        }
        const id = candidate.id;
        if (typeof id !== "string" || id.trim() === "") {
            throw new FlowError("graph node id must be a non-empty string");
        }
        const dependsOn = candidate.dependsOn ?? [];
        if (!Array.isArray(dependsOn) || dependsOn.some((item) => typeof item !== "string")) {
            throw new FlowError(`node ${id} dependsOn must be an array of node ids`);
        }
        const joinMode = candidate.joinMode ?? "all_success";
        if (!JOIN_MODES.has(joinMode)) {
            throw new FlowError(`node ${id} has unsupported joinMode: ${joinMode}`);
        }
        if (typeof candidate.run !== "function") {
            throw new FlowError(`node ${id} must provide a run function`);
        }
        return {
            id,
            dependsOn: [...dependsOn],
            run: candidate.run,
            priority: Number.isFinite(candidate.priority) ? candidate.priority : 0,
            when: candidate.when ?? null,
            joinMode,
            allowFailure: candidate.allowFailure === true,
            retries: Number.isInteger(candidate.retries) && candidate.retries > 0 ? candidate.retries : 0,
            backoffMs: Number.isFinite(candidate.backoffMs) && candidate.backoffMs > 0 ? candidate.backoffMs : 0,
            maxBackoffMs:
                Number.isFinite(candidate.maxBackoffMs) && candidate.maxBackoffMs > 0
                    ? candidate.maxBackoffMs
                    : 30000,
            timeoutMs:
                Number.isFinite(candidate.timeoutMs) && candidate.timeoutMs > 0 ? candidate.timeoutMs : 0,
            version: candidate.version ?? 1,
            params: candidate.params,
            index
        };
    });
    const byId = new Map();
    for (const node of nodes) {
        if (byId.has(node.id)) {
            throw new FlowError(`duplicate node id: ${node.id}`);
        }
        byId.set(node.id, node);
    }
    for (const node of nodes) {
        for (const dependency of node.dependsOn) {
            if (!byId.has(dependency)) {
                throw new FlowError(`node ${node.id} depends on unknown node ${dependency}`);
            }
        }
    }
    const children = new Map(nodes.map((node) => [node.id, []]));
    for (const node of nodes) {
        for (const dependency of node.dependsOn) {
            children.get(dependency).push(node.id);
        }
    }
    return { nodes, byId, children };
}

export function findCycle(graph) {
    const normalized = graph.byId ? graph : normalizeGraph(graph);
    const roots = normalized.nodes.filter((node) => node.dependsOn.length === 0);
    const visited = new Set();

    function visit(id, stack) {
        if (visited.has(id)) {
            return null;
        }
        visited.add(id);
        stack.push(id);
        for (const childId of normalized.children.get(id)) {
            const position = stack.indexOf(childId);
            if (position >= 0) {
                return stack.slice(position).concat(childId);
            }
            const cycle = visit(childId, stack);
            if (cycle) {
                return cycle;
            }
        }
        stack.pop();
        return null;
    }

    for (const root of roots) {
        const cycle = visit(root.id, []);
        if (cycle) {
            return cycle;
        }
    }
    return null;
}

export function validateGraph(graph) {
    const normalized = normalizeGraph(graph);
    const cycle = findCycle(normalized);
    if (cycle) {
        throw new CycleError(`cycle detected: ${cycle.join(" -> ")}`, cycle);
    }
    return normalized;
}

export function topologicalOrder(normalized) {
    const indegree = new Map();
    for (const node of normalized.nodes) {
        indegree.set(node.id, node.dependsOn.length);
    }
    const queue = normalized.nodes.filter((node) => indegree.get(node.id) === 0).map((node) => node.id);
    const order = [];
    while (queue.length > 0) {
        const id = queue.shift();
        order.push(id);
        for (const child of normalized.children.get(id)) {
            const next = indegree.get(child) - 1;
            indegree.set(child, next);
            if (next === 0) {
                queue.push(child);
            }
        }
    }
    if (order.length !== normalized.nodes.length) {
        const cycle = findCycle(normalized) ?? [];
        throw new CycleError(`cycle detected: ${cycle.join(" -> ")}`, cycle);
    }
    return order;
}

export function resolveJoin(node, parentStates) {
    const statuses = parentStates.map((state) => state.status);
    const allTerminal = statuses.every((status) => TERMINAL.has(status));
    if (node.joinMode === "all_done") {
        return statuses.every((status) => status === "succeeded" || status === "failed")
            ? "run"
            : "wait";
    }
    if (node.joinMode === "one_success") {
        if (statuses.includes("succeeded")) {
            return "run";
        }
        return allTerminal ? "skip" : "wait";
    }
    if (allTerminal) {
        return statuses.includes("failed") ? "skip" : "run";
    }
    return "wait";
}
