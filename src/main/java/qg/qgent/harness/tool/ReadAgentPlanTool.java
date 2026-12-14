package qg.qgent.harness.tool;

import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.service.AgentPlanService;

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
        description =
            "Read another Agent's current plan in the current Topic for coordination. "
                + "Read-only; cannot read other conversations.")
    public ToolOutput readAgentPlan(
        @ToolParam(description = "Target Agent ID from the current Topic member list")
        String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return ToolOutput.error("INVALID_ARGUMENT", "agentId must not be blank");
        }
        Long parsedId;
        try {
            parsedId = Long.valueOf(agentId.trim());
        } catch (NumberFormatException exception) {
            return ToolOutput.error("INVALID_ARGUMENT", "Invalid agentId");
        }
        return ToolErrors.execute("PLAN_READ_FAILED", "Failed to read agent plan", () -> {
            AgentPlanResponse plan = plans.readTopicAgentPlan(projectId, topicId, parsedId);
            String label =
                plan.agentName() != null && !plan.agentName().isBlank()
                    ? plan.agentName()
                    : "Agent " + plan.agentId();
            if (plan.steps().isEmpty()) {
                return ToolOutput.ok("Plan for " + label + " (agentId=" + plan.agentId() + "): empty.");
            }
            StringBuilder out = new StringBuilder();
            out.append("Plan for ")
                .append(label)
                .append(" (agentId=")
                .append(plan.agentId())
                .append(", ")
                .append(plan.completedCount())
                .append('/')
                .append(plan.totalCount())
                .append(" completed");
            if (plan.updatedAt() != null && !plan.updatedAt().isBlank()) {
                out.append(", updatedAt=").append(plan.updatedAt());
            }
            out.append("):");
            for (int i = 0; i < plan.steps().size(); i++) {
                PlanStep step = plan.steps().get(i);
                out.append('\n')
                    .append(i + 1)
                    .append(". [")
                    .append(step.status().name())
                    .append("] ")
                    .append(step.content());
            }
            return ToolOutput.ok(out.toString());
        });
    }
}
