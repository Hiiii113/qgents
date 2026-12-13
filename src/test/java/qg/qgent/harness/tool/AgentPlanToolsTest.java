package qg.qgent.harness.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.support.TestIds;

class AgentPlanToolsTest {

    @Test
    void updatePlanNormalizesStatusCaseReplacesOwnPlanAndNotifiesCallback() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), agentId = TestIds.next();
        AgentPlanService planService = mock(AgentPlanService.class);
        List<PlanStep> expected = List.of(
            new PlanStep("分析需求", PlanStepStatus.COMPLETED),
            new PlanStep("编写代码", PlanStepStatus.IN_PROGRESS));
        AgentPlanResponse saved = new AgentPlanResponse(
            projectId.toString(),
            topicId.toString(),
            agentId.toString(),
            "后端 Agent",
            null,
            expected,
            1,
            2,
            1L,
            "2026-12-13T12:00:00Z");
        when(planService.replacePlan(projectId, topicId, agentId, expected)).thenReturn(saved);
        AtomicReference<AgentPlanResponse> notified = new AtomicReference<>();

        UpdatePlanTool tool = new UpdatePlanTool(planService, projectId, topicId, agentId, notified::set);
        ToolResult result = tool.updatePlan(List.of(
            new UpdatePlanTool.StepInput("分析需求", "completed"),
            new UpdatePlanTool.StepInput("编写代码", "in_progress")));

        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("completedCount")).isEqualTo(1);
        assertThat(result.get("totalCount")).isEqualTo(2);
        assertThat(result.get("revision")).isEqualTo(1L);
        assertThat(notified.get()).isEqualTo(saved);
    }

    @Test
    void updatePlanRejectsInvalidStatusAndAllowsClearingWithEmptyList() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), agentId = TestIds.next();
        AgentPlanService planService = mock(AgentPlanService.class);
        AgentPlanResponse cleared = new AgentPlanResponse(
            projectId.toString(), topicId.toString(), agentId.toString(),
            "后端 Agent", null, List.of(), 0, 0, 2L, "2026-12-13T12:01:00Z");
        when(planService.replacePlan(projectId, topicId, agentId, List.of())).thenReturn(cleared);

        UpdatePlanTool tool = new UpdatePlanTool(planService, projectId, topicId, agentId, ignored -> {});
        ToolResult bad = tool.updatePlan(List.of(new UpdatePlanTool.StepInput("步骤", "doing")));
        assertThat(bad.get("ok")).isEqualTo(false);
        assertThat(bad.get("errorCode")).isEqualTo("INVALID_ARGUMENT");

        ToolResult empty = tool.updatePlan(List.of());
        assertThat(empty.get("ok")).isEqualTo(true);
        assertThat(empty.get("totalCount")).isEqualTo(0);
        verify(planService).replacePlan(eq(projectId), eq(topicId), eq(agentId), eq(List.of()));
    }

    @Test
    void readAgentPlanReadsMemberPlanAndRejectsOutsideAgent() {
        Long projectId = TestIds.next(), topicId = TestIds.next();
        Long peerId = TestIds.next(), outsideId = TestIds.next();
        AgentPlanService planService = mock(AgentPlanService.class);
        when(planService.readTopicAgentPlan(projectId, topicId, peerId))
            .thenReturn(new AgentPlanResponse(
                projectId.toString(), topicId.toString(), peerId.toString(),
                "前端 Agent", null,
                List.of(new PlanStep("联调接口", PlanStepStatus.IN_PROGRESS)),
                0, 1, 1L, "2026-12-13T12:00:00Z"));
        when(planService.readTopicAgentPlan(projectId, topicId, outsideId))
            .thenThrow(new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_NOT_IN_TOPIC", "只能查询当前 Topic 内 Agent 的计划"));

        ReadAgentPlanTool tool = new ReadAgentPlanTool(planService, projectId, topicId);

        ToolResult ok = tool.readAgentPlan(peerId.toString());
        assertThat(ok.get("ok")).isEqualTo(true);
        assertThat(ok.get("agentName")).isEqualTo("前端 Agent");
        assertThat(ok.get("totalCount")).isEqualTo(1);

        ToolResult forbidden = tool.readAgentPlan(outsideId.toString());
        assertThat(forbidden.get("ok")).isEqualTo(false);
        assertThat(forbidden.get("errorCode")).isEqualTo("AGENT_NOT_IN_TOPIC");
    }
}
