import { ExpressionError } from "./errors.mjs";

const IDENTIFIER_START = /[A-Za-z_$]/;
const IDENTIFIER_PART = /[A-Za-z0-9_$]/;

function tokenize(source) {
    const tokens = [];
    let index = 0;

    function push(type, value, start) {
        tokens.push({ type, value, start });
    }

    while (index < source.length) {
        const char = source[index];
        if (/\s/.test(char)) {
            index += 1;
            continue;
        }
        if (char === '"' || char === "'") {
            const quote = char;
            const start = index;
            index += 1;
            let value = "";
            while (index < source.length && source[index] !== quote) {
                value += source[index];
                index += 1;
            }
            if (index >= source.length) {
                throw new ExpressionError("unterminated string literal", start);
            }
            index += 1;
            push("string", value, start);
            continue;
        }
        if (/[0-9]/.test(char) || (char === "." && /[0-9]/.test(source[index + 1] ?? ""))) {
            const start = index;
            const match = /^(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?/.exec(source.slice(index));
            if (!match) {
                throw new ExpressionError("invalid number literal", start);
            }
            push("number", Number(match[0]), start);
            index += match[0].length;
            continue;
        }
        if (IDENTIFIER_START.test(char)) {
            const start = index;
            index += 1;
            while (index < source.length && IDENTIFIER_PART.test(source[index])) {
                index += 1;
            }
            push("name", source.slice(start, index), start);
            continue;
        }
        const three = source.slice(index, index + 3);
        if (three === "===" || three === "!==") {
            push("punct", three, index);
            index += 3;
            continue;
        }
        const two = source.slice(index, index + 2);
        if (["==", "!=", "<=", ">=", "&&", "||"].includes(two)) {
            push("punct", two, index);
            index += 2;
            continue;
        }
        if ("+-*/%!?:<>()[],.".includes(char)) {
            push("punct", char, index);
            index += 1;
            continue;
        }
        throw new ExpressionError(`unexpected character ${char}`, index);
    }
    push("eof", null, source.length);
    return tokens;
}

class Parser {
    constructor(source) {
        this.tokens = tokenize(source);
        this.index = 0;
    }

    peek() {
        return this.tokens[this.index];
    }

    match(value) {
        const token = this.peek();
        if (token.type === "punct" && token.value === value) {
            this.index += 1;
            return true;
        }
        return false;
    }

    expect(value) {
        if (!this.match(value)) {
            throw new ExpressionError(`expected ${value}`, this.peek().start);
        }
    }

    parse() {
        const expression = this.parseTernary();
        if (this.peek().type !== "eof") {
            throw new ExpressionError("unexpected trailing input", this.peek().start);
        }
        return expression;
    }

    parseTernary() {
        let node = this.parseLogical();
        while (this.match("?")) {
            const consequent = this.parseLogical();
            this.expect(":");
            const alternate = this.parseLogical();
            node = { type: "conditional", test: node, consequent, alternate };
        }
        return node;
    }

    parseLogical() {
        let left = this.parseComparison();
        while (true) {
            const token = this.peek();
            if (token.type !== "punct" || !["&&", "||"].includes(token.value)) {
                break;
            }
            this.index += 1;
            left = {
                type: "binary",
                operator: token.value,
                left,
                right: this.parseComparison()
            };
        }
        return left;
    }

    parseComparison() {
        let left = this.parseTerm();
        while (true) {
            const token = this.peek();
            if (token.type !== "punct" || !["<", "<=", ">", ">=", "==", "!=", "===", "!=="].includes(token.value)) {
                break;
            }
            this.index += 1;
            left = { type: "binary", operator: token.value, left, right: this.parseTerm() };
        }
        return left;
    }

    parseTerm() {
        let left = this.parseUnary();
        while (true) {
            const token = this.peek();
            if (token.type !== "punct" || !["+", "-", "*", "/", "%"].includes(token.value)) {
                break;
            }
            this.index += 1;
            left = { type: "binary", operator: token.value, left, right: this.parseUnary() };
        }
        return left;
    }

    parseUnary() {
        const token = this.peek();
        if (token.type === "punct" && ["!", "-", "+"].includes(token.value)) {
            this.index += 1;
            return { type: "unary", operator: token.value, argument: this.parseUnary() };
        }
        return this.parsePostfix();
    }

    parsePostfix() {
        let node = this.parsePrimary();
        while (this.match(".")) {
            const token = this.peek();
            if (token.type !== "name") {
                throw new ExpressionError("expected property name", token.start);
            }
            this.index += 1;
            node = {
                type: "member",
                object: node,
                property: { type: "literal", value: token.value }
            };
        }
        return node;
    }

    parsePrimary() {
        const token = this.peek();
        if (token.type === "number" || token.type === "string") {
            this.index += 1;
            return { type: "literal", value: token.value };
        }
        if (token.type === "name") {
            this.index += 1;
            if (token.value === "true") return { type: "literal", value: true };
            if (token.value === "false") return { type: "literal", value: false };
            if (token.value === "null") return { type: "literal", value: null };
            return { type: "identifier", name: token.value };
        }
        if (this.match("(")) {
            const expression = this.parseTernary();
            this.expect(")");
            return expression;
        }
        throw new ExpressionError("unexpected token", token.start);
    }
}

function evaluateNode(node, context) {
    switch (node.type) {
        case "literal":
            return node.value;
        case "identifier":
            return context[node.name];
        case "member":
            return evaluateNode(node.object, context)[node.property.value];
        case "unary": {
            const value = evaluateNode(node.argument, context);
            if (node.operator === "!") return !value;
            if (node.operator === "-") return -value;
            return +value;
        }
        case "binary": {
            const left = evaluateNode(node.left, context);
            const right = evaluateNode(node.right, context);
            switch (node.operator) {
                case "+":
                    return left + right;
                case "-":
                    return left - right;
                case "*":
                    return left * right;
                case "/":
                    return left / right;
                case "%":
                    return left % right;
                case "==":
                case "===":
                    return left == right;
                case "!=":
                case "!==":
                    return left != right;
                case "<":
                    return left < right;
                case "<=":
                    return left <= right;
                case ">":
                    return left > right;
                case ">=":
                    return left >= right;
                case "&&":
                    return left && right;
                case "||":
                    return left || right;
                default:
                    throw new ExpressionError(`unsupported operator ${node.operator}`);
            }
        }
        case "conditional": {
            const test = evaluateNode(node.test, context);
            const consequent = evaluateNode(node.consequent, context);
            const alternate = evaluateNode(node.alternate, context);
            return test ? consequent : alternate;
        }
        default:
            throw new ExpressionError(`unsupported node type ${node.type}`);
    }
}

export function evaluateExpression(source, context = {}) {
    if (typeof source !== "string" || source.trim() === "") {
        throw new ExpressionError("expression must be a non-empty string");
    }
    const ast = new Parser(source).parse();
    return evaluateNode(ast, context);
}

export const evaluate = evaluateExpression;
