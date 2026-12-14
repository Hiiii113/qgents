package qg.qgent.harness.tool;

import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.service.AgentPlanService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
        @ToolParam(description = "步骤内容（简短明确）") String content,
        @ToolParam(description = "步骤状态：PENDING | IN_PROGRESS | COMPLETED") String status) {}

    @Tool(
        name = "update_plan",
        description =
            "完整替换你在当前会话维护的计划清单；传空数组 [] 表示清空计划。每一步含 content 和 status（PENDING/IN_PROGRESS/COMPLETED），最多只能有一项为 IN_PROGRESS。")
    public ToolResult updatePlan(
        @ToolParam(description = "有序计划步骤列表；传 [] 清空当前计划") List<StepInput> steps) {
        if (steps == null) {
            return ToolResult.error("INVALID_ARGUMENT", "steps 不能为空，清空请传 []");
        }
        List<PlanStep> parsed = new ArrayList<>(steps.size());
        for (StepInput item : steps) {
            if (item == null || item.content() == null || item.content().isBlank() || item.status() == null) {
                return ToolResult.error("INVALID_ARGUMENT", "每条步骤都需要非空 content 和有效 status");
            }
            PlanStepStatus status;
            try {
                status = PlanStepStatus.valueOf(item.status().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                return ToolResult.error(
                    "INVALID_ARGUMENT", "步骤 status 必须是 PENDING、IN_PROGRESS 或 COMPLETED");
            }
            parsed.add(new PlanStep(item.content().trim(), status));
        }
        return ToolErrors.call("PLAN_UPDATE_FAILED", "更新计划失败", () -> {
            AgentPlanResponse saved = plans.replacePlan(projectId, topicId, agentId, parsed);
            if (onUpdated != null) {
                onUpdated.accept(saved);
            }
            ToolResult result = ToolResult.ok();
            result.put(
                "steps",
                saved.steps().stream()
                    .map(s -> Map.of("content", s.content(), "status", s.status().name()))
                    .toList());
            result.put("completedCount", saved.completedCount());
            result.put("totalCount", saved.totalCount());
            result.put("revision", saved.revision());
            return result;
        });
    }
}
