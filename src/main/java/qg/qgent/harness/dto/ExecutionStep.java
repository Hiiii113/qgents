package qg.qgent.harness.dto;

/**
 * 运行中的单条执行步骤：仅含简短可读动作摘要与状态，不包含原始工具输入输出或内部思考。
 */
public record ExecutionStep(
    String stepId,
    int sequence,
    String summary,
    ExecutionStepStatus status,
    boolean fromSubagent,
    String startedAt,
    String finishedAt) {
}
