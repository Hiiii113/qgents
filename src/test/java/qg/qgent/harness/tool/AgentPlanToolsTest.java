package qg.qgent.harness.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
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
        ToolOutput result = tool.updatePlan(List.of(
            new UpdatePlanTool.StepInput("分析需求", "completed"),
            new UpdatePlanTool.StepInput("编写代码", "in_progress")));

        assertThat(result.isOk()).isTrue();
        assertThat(result.text()).contains("revision 1", "1/2 completed").doesNotContain("\"ok\"");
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
        ToolOutput bad = tool.updatePlan(List.of(new UpdatePlanTool.StepInput("步骤", "doing")));
        assertThat(bad.isFailed()).isTrue();
        assertThat(bad.errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(bad.text()).doesNotContain("\"ok\"");

        ToolOutput empty = tool.updatePlan(List.of());
        assertThat(empty.isOk()).isTrue();
        assertThat(empty.text()).contains("Cleared plan", "revision 2").doesNotContain("\"ok\"");
    }

    @Test
    void readAgentPlanReadsMemberPlanOmitsEmptyFieldsAndRejectsOutsideAgent() {
        Long projectId = TestIds.next(), topicId = TestIds.next();
        Long peerId = TestIds.next(), emptyPeerId = TestIds.next(), outsideId = TestIds.next();
        AgentPlanService planService = mock(AgentPlanService.class);
        when(planService.readTopicAgentPlan(projectId, topicId, peerId))
            .thenReturn(new AgentPlanResponse(
                projectId.toString(), topicId.toString(), peerId.toString(),
                "前端 Agent", null,
                List.of(new PlanStep("联调接口", PlanStepStatus.IN_PROGRESS)),
                0, 1, 1L, "2026-12-13T12:00:00Z"));
        when(planService.readTopicAgentPlan(projectId, topicId, emptyPeerId))
            .thenReturn(new AgentPlanResponse(
                projectId.toString(), topicId.toString(), emptyPeerId.toString(),
                "测试 Agent", null, List.of(), 0, 0, 0L, null));
        when(planService.readTopicAgentPlan(projectId, topicId, outsideId))
            .thenThrow(new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_NOT_IN_TOPIC", "只能查询当前 Topic 内 Agent 的计划"));

        ReadAgentPlanTool tool = new ReadAgentPlanTool(planService, projectId, topicId);

        ToolOutput ok = tool.readAgentPlan(peerId.toString());
        assertThat(ok.isOk()).isTrue();
        assertThat(ok.text())
            .contains("前端 Agent", "agentId=" + peerId, "0/1 completed", "[IN_PROGRESS] 联调接口")
            .doesNotContain("\"ok\"");

        ToolOutput empty = tool.readAgentPlan(emptyPeerId.toString());
        assertThat(empty.isOk()).isTrue();
        assertThat(empty.text())
            .contains("测试 Agent", "agentId=" + emptyPeerId, "empty")
            .doesNotContain("updatedAt", "null");

        ToolOutput forbidden = tool.readAgentPlan(outsideId.toString());
        assertThat(forbidden.isFailed()).isTrue();
        assertThat(forbidden.errorCode()).isEqualTo("AGENT_NOT_IN_TOPIC");
        assertThat(forbidden.text()).contains("AGENT_NOT_IN_TOPIC").doesNotContain("\"ok\"");
    }
}
