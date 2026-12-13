package qg.qgent.harness.dto;

/**
 * 右侧面板执行步骤的展示状态（口径与 #59 一致，基于 agent_run_tools.state 映射）。
 */
public enum ExecutionStepStatus {
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    UNKNOWN;

    public boolean isTerminal() {
        return this != RUNNING;
    }
}
