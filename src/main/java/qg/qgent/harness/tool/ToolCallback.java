package qg.qgent.harness.tool;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 注册后的单个工具：模型可见的元数据加按 JSON 参数调用的入口。
 * {@code inputSchema} 与入参是 JSON 文本；通过 {@link #of} 创建的工具通过 {@link ToolOutput}
 * 分离模型可见文本与内部执行状态，通过旧构造函数创建的工具仍返回原始文本供运行时兼容解析。
 * {@code parallelWhen} 按本次调用的参数判定能否与其他调用并行，读到写调用的工具只放行只读参数。
 */
public final class ToolCallback {
    private final String name;
    private final String description;
    private final String inputSchema;
    private final Predicate<String> parallelWhen;
    private final Function<String, ToolOutput> structuredExecution;
    private final Function<String, String> legacyInvocation;

    public ToolCallback(
        String name,
        String description,
        String inputSchema,
        Predicate<String> parallelWhen,
        Function<String, String> invocation) {
        this(name, description, inputSchema, parallelWhen, null, Objects.requireNonNull(invocation, "invocation"));
    }

    public ToolCallback(
        String name,
        String description,
        String inputSchema,
        boolean parallel,
        Function<String, String> invocation) {
        this(name, description, inputSchema, arguments -> parallel, invocation);
    }

    private ToolCallback(
        String name,
        String description,
        String inputSchema,
        Predicate<String> parallelWhen,
        Function<String, ToolOutput> structuredExecution,
        Function<String, String> legacyInvocation) {
        this.name = Objects.requireNonNull(name, "name");
        this.description = description;
        this.inputSchema = inputSchema;
        this.parallelWhen = Objects.requireNonNull(parallelWhen, "parallelWhen");
        this.structuredExecution = structuredExecution;
        this.legacyInvocation = legacyInvocation;
    }

    public static ToolCallback of(
        String name,
        String description,
        String inputSchema,
        boolean parallel,
        Function<String, ToolOutput> execution) {
        return of(name, description, inputSchema, arguments -> parallel, execution);
    }

    public static ToolCallback of(
        String name,
        String description,
        String inputSchema,
        Predicate<String> parallelWhen,
        Function<String, ToolOutput> execution) {
        return new ToolCallback(
            name,
            description,
            inputSchema,
            parallelWhen,
            Objects.requireNonNull(execution, "execution"),
            null);
    }

    public String name() {
        return name;
    }

    public String description() {
        return description;
    }

    public String inputSchema() {
        return inputSchema;
    }

    public Predicate<String> parallelWhen() {
        return parallelWhen;
    }

    public boolean structured() {
        return structuredExecution != null;
    }

    public boolean parallel(String arguments) {
        return parallelWhen.test(arguments);
    }

    public ToolOutput execute(String arguments) {
        if (structuredExecution != null) {
            ToolOutput output = structuredExecution.apply(arguments);
            return output == null ? ToolOutput.done("") : output;
        }
        return ToolOutput.done(legacyInvocation.apply(arguments));
    }

    public String call(String arguments) {
        if (structuredExecution != null) {
            return execute(arguments).text();
        }
        return legacyInvocation.apply(arguments);
    }
}
