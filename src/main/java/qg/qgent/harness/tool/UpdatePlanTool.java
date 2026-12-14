package qg.qgent.harness.tool;

import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.service.AgentPlanService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 根运行维护自己在本会话（Topic 或私聊）当前计划的工具；归属固定取自当前会话与 Agent 身份。
 */
public final class UpdatePlanTool {
    private final AgentPlanService plans;
    private final Long projectId;
    private final Long topicId;
    private final Long agentId;
    private final Consumer<AgentPlanResponse> onUpdated;

    public UpdatePlanTool(
        AgentPlanService plans,
        Long projectId,
        Long topicId,
        Long agentId,
        Consumer<AgentPlanResponse> onUpdated) {
        this.plans = plans;
        this.projectId = projectId;
        this.topicId = topicId;
        this.agentId = agentId;
        this.onUpdated = onUpdated;
    }

    public record StepInput(
        @ToolParam(description = "Concise step description") String content,
        @ToolParam(description = "PENDING | IN_PROGRESS | COMPLETED") String status) {}

    @Tool(
        name = "update_plan",
        description =
            "Replace your current plan in this conversation; pass [] to clear it. "
                + "Each step requires content and status (PENDING, IN_PROGRESS, or COMPLETED), with at most one IN_PROGRESS.")
    public ToolOutput updatePlan(
        @ToolParam(description = "Ordered list of plan steps; pass [] to clear")
        List<StepInput> steps) {
        if (steps == null) {
            return ToolOutput.error("INVALID_ARGUMENT", "steps is required; pass [] to clear the plan");
        }
        List<PlanStep> parsed = new ArrayList<>(steps.size());
        for (StepInput item : steps) {
            if (item == null || item.content() == null || item.content().isBlank() || item.status() == null) {
                return ToolOutput.error(
                    "INVALID_ARGUMENT", "Each step requires non-blank content and a valid status");
            }
            PlanStepStatus status;
            try {
                status = PlanStepStatus.valueOf(item.status().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                return ToolOutput.error(
                    "INVALID_ARGUMENT", "Step status must be PENDING, IN_PROGRESS, or COMPLETED");
            }
            parsed.add(new PlanStep(item.content().trim(), status));
        }
        return ToolErrors.execute("PLAN_UPDATE_FAILED", "Failed to update plan", () -> {
            AgentPlanResponse saved = plans.replacePlan(projectId, topicId, agentId, parsed);
            if (onUpdated != null) {
                onUpdated.accept(saved);
            }
            if (saved.steps().isEmpty()) {
                return ToolOutput.ok("Cleared plan (revision " + saved.revision() + ").");
            }
            return ToolOutput.ok(
                "Updated plan (revision "
                    + saved.revision()
                    + ", "
                    + saved.completedCount()
                    + "/"
                    + saved.totalCount()
                    + " completed).");
        });
    }
}
