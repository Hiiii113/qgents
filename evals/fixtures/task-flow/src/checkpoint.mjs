import { createHash } from "node:crypto";

export function stableStringify(value) {
    return JSON.stringify(value);
}

export function computeFingerprint(input = {}) {
    const version = input.version ?? 1;
    const params = input.params ?? null;
    const upstream = Array.isArray(input.upstream) ? input.upstream : [];
    const payload = { version, params, upstream };
    return createHash("sha256").update(JSON.stringify(payload)).digest("hex");
}

export function createCheckpoint() {
    return { version: 1, nodes: {} };
}

export function saveCheckpoint(checkpoint) {
    return JSON.stringify(checkpoint, null, 2);
}

export function loadCheckpoint(value) {
    if (value === null || value === undefined || value === "") {
        return null;
    }
    if (typeof value === "string") {
        return JSON.parse(value);
    }
    return value;
}
