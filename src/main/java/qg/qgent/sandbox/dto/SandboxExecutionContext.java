package qg.qgent.sandbox.dto;

import java.util.function.Supplier;

/**
 * 工具回调的固定签名无法携带 AgentRun，由回调线程提供命令取消所需的运行编号。
 */
public final class SandboxExecutionContext {
    private static final ThreadLocal<Execution> CURRENT = new ThreadLocal<>();

    private record Execution(Long agentRunId, Long rootRunId) {}

    private SandboxExecutionContext() {
    }

    public static Long currentAgentRunId() {
        Execution execution = CURRENT.get();
        return execution == null ? null : execution.agentRunId();
    }

    public static Long currentRootRunId() {
        Execution execution = CURRENT.get();
        return execution == null ? null : execution.rootRunId();
    }

    public static void bindRootRun(Long rootRunId) {
        Execution execution = CURRENT.get();
        if (execution != null) CURRENT.set(new Execution(execution.agentRunId(), rootRunId));
    }

    public static <T> T within(Long agentRunId, Supplier<T> body) {
        Execution previous = CURRENT.get();
        CURRENT.set(new Execution(agentRunId, null));
        try {
            return body.get();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }
}
