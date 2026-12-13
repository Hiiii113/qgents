package qg.qgent.harness.tool;

import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.service.AgentPlanService;

import java.util.Map;

/**
 * 在当前 Topic 内按需只读查询其他成员 Agent 的当前计划（遵守 ADR-0003，不跨会话）。
 */
public final class ReadAgentPlanTool {
    private final AgentPlanService plans;
    private final Long projectId;
    private final Long topicId;

    public ReadAgentPlanTool(AgentPlanService plans, Long projectId, Long topicId) {
        this.plans = plans;
        this.projectId = projectId;
        this.topicId = topicId;
    }

    @Tool(
        name = "read_agent_plan",
        description = "只读查询当前 Topic 内指定 Agent 的当前计划，用于协作对齐；不能修改他人计划，也不能查询其他会话。")
    public ToolResult readAgentPlan(
        @ToolParam(description = "目标 Agent ID（来自当前 Topic 成员列表）") String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return ToolResult.error("INVALID_ARGUMENT", "agentId 不能为空");
        }
        Long parsedId;
        try {
            parsedId = Long.valueOf(agentId.trim());
        } catch (NumberFormatException exception) {
            return ToolResult.error("INVALID_ARGUMENT", "agentId 无效");
        }
        return ToolErrors.call("PLAN_READ_FAILED", "查询计划失败", () -> {
            AgentPlanResponse plan = plans.readTopicAgentPlan(projectId, topicId, parsedId);
            ToolResult result = ToolResult.ok();
            result.put("agentId", plan.agentId());
            result.put("agentName", plan.agentName());
            result.put(
                "steps",
                plan.steps().stream()
                    .map(s -> Map.of("content", s.content(), "status", s.status().name()))
                    .toList());
            result.put("completedCount", plan.completedCount());
            result.put("totalCount", plan.totalCount());
            result.put("updatedAt", plan.updatedAt());
            return result;
        });
    }
}
