package qg.qgent.harness.dto;

/**
 * 计划中的单条步骤：有序内容与状态。
 */
public record PlanStep(String content, PlanStepStatus status) {
}
