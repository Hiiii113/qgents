package qg.qgent.harness.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 注册后的单个工具：模型可见的元数据加按 JSON 参数调用的入口。
 * {@code inputSchema} 保留 JSON 对象，入参是 JSON 文本；通过 {@link ToolOutput} 分离模型可见文本与内部执行状态。
 * {@code parallelWhen} 按本次调用的参数判定能否与其他调用并行，读到写调用的工具只放行只读参数。
 */
public final class ToolCallback {
    private final String name;
    private final String description;
    private final ObjectNode inputSchema;
    private final Predicate<String> parallelWhen;
    private final Function<String, ToolOutput> execution;

    private ToolCallback(
        String name,
        String description,
        ObjectNode inputSchema,
        Predicate<String> parallelWhen,
        Function<String, ToolOutput> execution) {
        this.name = Objects.requireNonNull(name, "name");
        this.description = description;
        this.inputSchema = inputSchema;
        this.parallelWhen = Objects.requireNonNull(parallelWhen, "parallelWhen");
        this.execution = Objects.requireNonNull(execution, "execution");
    }

    public static ToolCallback of(
        String name,
        String description,
        ObjectNode inputSchema,
        boolean parallel,
        Function<String, ToolOutput> execution) {
        return of(name, description, inputSchema, arguments -> parallel, execution);
    }

    public static ToolCallback of(
        String name,
        String description,
        ObjectNode inputSchema,
        Predicate<String> parallelWhen,
        Function<String, ToolOutput> execution) {
        return new ToolCallback(name, description, inputSchema, parallelWhen, execution);
    }

    public String name() {
        return name;
    }

    public String description() {
        return description;
    }

    public ObjectNode inputSchema() {
        return inputSchema;
    }

    public Predicate<String> parallelWhen() {
        return parallelWhen;
    }

    public boolean parallel(String arguments) {
        return parallelWhen.test(arguments);
    }

    public ToolOutput execute(String arguments) {
        ToolOutput output = execution.apply(arguments);
        return output == null ? ToolOutput.done("") : output;
    }

    public String call(String arguments) {
        return execute(arguments).text();
    }
}
