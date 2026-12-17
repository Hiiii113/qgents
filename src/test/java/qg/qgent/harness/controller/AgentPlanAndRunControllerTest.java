package qg.qgent.harness.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.dto.ExecutionStep;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.dto.RunWorkspace;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.support.TestIds;

/**
 * 验证 #61 新增与扩展的 REST 契约路径、参数及 JSON 字段形状。
 */
class AgentPlanAndRunControllerTest {
    private final Long actor = TestIds.next();
    private final Long projectId = TestIds.next();
    private final Long topicId = TestIds.next();
    private final Long agentId = TestIds.next();
    private final Long runId = TestIds.next();

    private final AgentStreamService streams = mock(AgentStreamService.class);
    private final AgentPlanService plans = mock(AgentPlanService.class);
    private final AgentRunService runs = mock(AgentRunService.class);
    private final MockMvc mvc =
        MockMvcBuilders.standaloneSetup(
                new AgentRunController(streams),
                new AgentPlanController(plans),
                new AgentCancellationController(runs))
            .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
            .build();

    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext()
            .setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void exposesActiveRunContractFieldsAndRunCancellationEndpoint() throws Exception {
        AgentRunSnapshot snapshot =
            new AgentRunSnapshot(
                runId.toString(),
                null,
                runId.toString(),
                projectId.toString(),
                topicId.toString(),
                agentId.toString(),
                "后端 Agent",
                null,
                "100",
                actor.toString(),
                true,
                "RUNNING",
                null,
                1,
                0,
                0L,
                0L,
                0.0,
                3L,
                "读取文件 App.java",
                true,
                "实现后端接口",
                1,
                2,
                new RunWorkspace("55", "工作区 #55"),
                List.of(
                    new ExecutionStep(
                        runId + ":c1",
                        1,
                        "读取文件 App.java",
                        ExecutionStepStatus.RUNNING,
                        false,
                        "2026-12-13T12:00:00Z",
                        null)),
                null,
                "2026-12-13T12:00:00Z",
                null);
        when(streams.recentRuns(projectId, topicId, actor, 20, true)).thenReturn(List.of(snapshot));
        when(runs.cancelRun(actor, projectId, runId)).thenReturn(1);

        mvc.perform(
                get("/api/v1/projects/{projectId}/agent-runs", projectId)
                    .param("topicId", topicId.toString())
                    .param("activeOnly", "true"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data[0].runId").value(runId.toString()))
            .andExpect(jsonPath("$.data[0].agentName").value("后端 Agent"))
            .andExpect(jsonPath("$.data[0].createdBy").value(actor.toString()))
            .andExpect(jsonPath("$.data[0].canCancel").value(true))
            .andExpect(jsonPath("$.data[0].planAdopted").value(true))
            .andExpect(jsonPath("$.data[0].currentPlanStep").value("实现后端接口"))
            .andExpect(jsonPath("$.data[0].planCompletedCount").value(1))
            .andExpect(jsonPath("$.data[0].planTotalCount").value(2))
            .andExpect(jsonPath("$.data[0].workspace.workspaceId").value("55"))
            .andExpect(jsonPath("$.data[0].workspace.name").value("工作区 #55"))
            .andExpect(jsonPath("$.data[0].workspace.isDefault").doesNotExist())
            .andExpect(jsonPath("$.data[0].steps[0].stepId").value(runId + ":c1"))
            .andExpect(jsonPath("$.data[0].steps[0].summary").value("读取文件 App.java"))
            .andExpect(jsonPath("$.data[0].steps[0].status").value("RUNNING"))
            .andExpect(jsonPath("$.data[0].steps[0].fromSubagent").value(false));

        mvc.perform(post("/api/v1/projects/{projectId}/agent-runs/{runId}/cancel", projectId, runId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.cancelledRuns").value(1));
    }

    @Test
    void exposesReadOnlyAgentPlansListAndSingleAgentPlanEndpoints() throws Exception {
        AgentPlanResponse plan =
            new AgentPlanResponse(
                projectId.toString(),
                topicId.toString(),
                agentId.toString(),
                "后端 Agent",
                null,
                List.of(
                    new PlanStep("确认契约", PlanStepStatus.COMPLETED),
                    new PlanStep("编写测试", PlanStepStatus.IN_PROGRESS)),
                1,
                2,
                4L,
                "2026-12-13T12:05:00Z");
        when(plans.listPlans(actor, projectId, topicId)).thenReturn(List.of(plan));
        when(plans.getPlan(actor, projectId, topicId, agentId)).thenReturn(plan);

        mvc.perform(
                get("/api/v1/projects/{projectId}/agent-plans", projectId)
                    .param("topicId", topicId.toString()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data[0].agentId").value(agentId.toString()))
            .andExpect(jsonPath("$.data[0].agentName").value("后端 Agent"))
            .andExpect(jsonPath("$.data[0].steps[0].content").value("确认契约"))
            .andExpect(jsonPath("$.data[0].steps[0].status").value("COMPLETED"))
            .andExpect(jsonPath("$.data[0].steps[1].status").value("IN_PROGRESS"))
            .andExpect(jsonPath("$.data[0].completedCount").value(1))
            .andExpect(jsonPath("$.data[0].totalCount").value(2))
            .andExpect(jsonPath("$.data[0].revision").value(4));

        mvc.perform(
                get("/api/v1/projects/{projectId}/agent-plans/{agentId}", projectId, agentId)
                    .param("topicId", topicId.toString()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.agentId").value(agentId.toString()))
            .andExpect(jsonPath("$.data.revision").value(4));
    }
}
