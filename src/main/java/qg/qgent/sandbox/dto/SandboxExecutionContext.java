package qg.qgent.sandbox.dto;

import java.util.function.Supplier;

/**
 * 工具回调的固定签名无法携带 AgentRun，由回调线程提供命令取消所需的运行编号。
 */
public final class SandboxExecutionContext {
    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();

    private SandboxExecutionContext() {
    }

    public static Long currentAgentRunId() {
        return CURRENT.get();
    }

    public static <T> T within(Long agentRunId, Supplier<T> body) {
        Long previous = CURRENT.get();
        CURRENT.set(agentRunId);
        try {
            return body.get();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }
}
