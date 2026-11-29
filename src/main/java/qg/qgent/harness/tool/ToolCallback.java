package qg.qgent.harness.tool;

import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 注册后的单个工具：模型可见的元数据加按 JSON 参数调用的入口。
 * {@code inputSchema}、{@code call} 的入参与结果都是 JSON 文本。
 * {@code parallelWhen} 按本次调用的参数判定能否与其他调用并行，读到写调用的工具只放行只读参数。
 */
public record ToolCallback(
    String name,
    String description,
    String inputSchema,
    Predicate<String> parallelWhen,
    Function<String, String> invocation) {

    public ToolCallback(
        String name,
        String description,
        String inputSchema,
        boolean parallel,
        Function<String, String> invocation) {
        this(name, description, inputSchema, arguments -> parallel, invocation);
    }

    public boolean parallel(String arguments) {
        return parallelWhen.test(arguments);
    }

    public String call(String arguments) {
        return invocation.apply(arguments);
    }
}
