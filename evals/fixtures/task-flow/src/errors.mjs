export class FlowError extends Error {
    constructor(message, options = {}) {
        super(message, options);
        this.name = "FlowError";
        this.code = options.code ?? "FLOW_ERROR";
        if (options.cause !== undefined) {
            this.cause = options.cause;
        }
    }
}

export class CycleError extends FlowError {
    constructor(message, cycle = []) {
        super(message, { code: "CYCLE" });
        this.name = "CycleError";
        this.cycle = cycle;
    }
}

export class SecurityError extends FlowError {
    constructor(message) {
        super(message, { code: "SECURITY" });
        this.name = "SecurityError";
    }
}

export class ExpressionError extends FlowError {
    constructor(message, position = null) {
        super(message, { code: "EXPRESSION" });
        this.name = "ExpressionError";
        this.position = position;
    }
}

export class AbortError extends FlowError {
    constructor(message = "flow aborted") {
        super(message, { code: "ABORTED" });
        this.name = "AbortError";
    }
}

export class TimeoutError extends FlowError {
    constructor(message = "task timed out") {
        super(message, { code: "TIMEOUT" });
        this.name = "TimeoutError";
    }
}
