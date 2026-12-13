package qg.qgent.harness.dto;

import java.util.List;

/**
 * 会话内某个 Agent 的当前计划（只读视图，供 REST 与 agent-plan.updated 共用）。
 */
public record AgentPlanResponse(
    String projectId,
    String topicId,
    String agentId,
    String agentName,
    String agentAvatarUrl,
    List<PlanStep> steps,
    int completedCount,
    int totalCount,
    long revision,
    String updatedAt) {
}
