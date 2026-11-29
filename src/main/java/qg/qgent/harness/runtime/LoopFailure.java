package qg.qgent.harness.runtime;

/**
 * AgentLoop 抛出的未分类异常：附带异常发生时的轮次与累计用量快照。
 * <p>
 * 异常路径同样要把已执行轮次和已产生的用量结算进 agent_runs，避免最昂贵的失败没有账单。
 * 已分类的模型失败（限流、5xx、超时）仍以 {@link AgentLoop.Result} 返回，不会包装成本异常。
 */
public final class LoopFailure extends RuntimeException {
    private final AgentLoop.Result snapshot;

    public LoopFailure(AgentLoop.Result snapshot, Throwable cause) {
        super(cause == null ? null : cause.getMessage(), cause);
        this.snapshot = snapshot;
    }

    /**
     * 异常发生时的部分结果：轮次与累计用量，正文与失败码由调用方按普通失败处理。
     */
    public AgentLoop.Result snapshot() {
        return snapshot;
    }
}
