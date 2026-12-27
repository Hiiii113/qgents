package qg.qgent.agent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.dto.AgentApplicationRequest;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.support.TestIds;

/** Agent 申请与审批工具：申请帮成员起草，待审批列表只读，审批按申请 ID 交给服务端核验。 */
class AgentApplicationToolsTest {

    private final AgentApplicationService applications = mock(AgentApplicationService.class);
    private final Long actor = TestIds.next();
    private final Long projectId = TestIds.next();
    private final Long confirmationId = TestIds.next();
    private final AgentApplicationTools tools =
            new AgentApplicationTools(applications, actor, projectId, confirmationId);

    @Test
    void exposesApplicationAndApprovalTools() {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        assertThat(registry.callbacks())
                .extracting(ToolCallback::name)
                .containsExactlyInAnyOrder(
                        "submit_agent_application",
                        "list_pending_agent_applications",
                        "approve_agent_application",
                        "reject_agent_application");
        // 待审批列表只读可并行；提交与审批改变申请状态，必须保持顺序屏障。
        assertThat(registry.callbacks())
                .filteredOn(callback -> callback.name().equals("list_pending_agent_applications"))
                .allSatisfy(callback -> assertThat(callback.parallel("{}")).isTrue());
        assertThat(registry.callbacks())
                .filteredOn(callback -> !callback.name().equals("list_pending_agent_applications"))
                .allSatisfy(callback -> assertThat(callback.parallel("{}")).isFalse());
    }

    @Test
    void submittedApplicationIsStoredForTheCurrentProjectAndWaitsForApproval() {
        AgentEntity application = pending(TestIds.next());
        when(applications.apply(eq(actor), eq(projectId), any(AgentApplicationRequest.class)))
                .thenReturn(application);

        ToolOutput result =
                tools.submitAgentApplication("评审助手", "负责代码评审", "你负责评审 Pull Request", "");

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("applicationId=" + application.getId(), "status=PENDING")
                .doesNotContain("\"ok\"");
        verify(applications)
                .apply(
                        eq(actor),
                        eq(projectId),
                        argThat(request ->
                                "评审助手".equals(request.name())
                                        && "负责代码评审".equals(request.description())
                                        && "你负责评审 Pull Request".equals(request.systemPrompt())
                                        && request.avatarUrl() == null));
    }

    @Test
    void applicationWithoutNameIsRejectedWithoutTouchingTheService() {
        ToolOutput result = tools.submitAgentApplication("  ", null, "提示词", null);

        assertThat(result.isFailed()).isTrue();
        assertThat(result.errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(result.text()).doesNotContain("\"ok\"");
        verify(applications, never()).apply(any(), any(), any());
    }

    @Test
    void pendingApplicationsPreserveOriginalTextAndOmitBlankDescription() {
        AgentEntity first = pending(TestIds.next());
        AgentEntity second = pending(TestIds.next());
        second.setName("安全审计");
        second.setDescription(null);
        when(applications.pendingApplications(actor, projectId)).thenReturn(List.of(first, second));

        ToolOutput result = tools.listPendingAgentApplications();

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains(
                        "applicationId=" + first.getId(),
                        "name=评审助手",
                        "description: 负责代码评审",
                        "systemPrompt: 你负责评审 Pull Request",
                        "applicationId=" + second.getId(),
                        "name=安全审计")
                .doesNotContain("\"ok\"", "null", "[truncated]");
        // Blank description is omitted rather than rendered as an empty field.
        assertThat(result.text().split("description:")).hasSize(2);
    }

    @Test
    void longPendingSystemPromptsAreTruncatedAndMarked() {
        AgentEntity pending = pending(TestIds.next());
        pending.setSystemPrompt("规".repeat(500));
        when(applications.pendingApplications(actor, projectId)).thenReturn(List.of(pending));

        ToolOutput result = tools.listPendingAgentApplications();

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("规".repeat(400) + "...", "[truncated]")
                .doesNotContain("规".repeat(401));
    }

    @Test
    void emptyPendingQueueReturnsConciseMessage() {
        when(applications.pendingApplications(actor, projectId)).thenReturn(List.of());

        ToolOutput result = tools.listPendingAgentApplications();

        assertThat(result.isOk()).isTrue();
        assertThat(result.text()).isEqualTo("No pending agent applications.");
    }

    @Test
    void approvalUsesTheApplicationIdAndReturnsTheActivatedAgent() {
        AgentEntity activated = pending(TestIds.next());
        activated.setStatus(AgentEntity.STATUS_ACTIVE);
        when(applications.approve(actor, projectId, activated.getId(), confirmationId)).thenReturn(activated);

        ToolOutput result = tools.approveAgentApplication(activated.getId().toString());

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("applicationId=" + activated.getId(), "status=ACTIVE")
                .doesNotContain("\"ok\"");
        verify(applications).approve(actor, projectId, activated.getId(), confirmationId);
    }

    @Test
    void invalidApplicationIdIsAToolErrorWithoutTouchingTheService() {
        ToolOutput approve = tools.approveAgentApplication("评审助手");
        assertThat(approve.isFailed()).isTrue();
        assertThat(approve.errorCode()).isEqualTo("AGENT_APPLICATION_ID_INVALID");
        ToolOutput reject = tools.rejectAgentApplication(" ");
        assertThat(reject.isFailed()).isTrue();
        assertThat(reject.errorCode()).isEqualTo("AGENT_APPLICATION_ID_INVALID");
        verify(applications, never()).approve(any(), any(), any(), any());
        verify(applications, never()).reject(any(), any(), any(), any());
    }

    @Test
    void approvalRejectionBecomesToolError() {
        Long application = TestIds.next();
        when(applications.approve(actor, projectId, application, confirmationId))
                .thenThrow(
                        new ApiException(
                                HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"));

        ToolOutput result = tools.approveAgentApplication(application.toString());

        assertThat(result.isFailed()).isTrue();
        assertThat(result.errorCode()).isEqualTo("PROJECT_ADMIN_REQUIRED");
        assertThat(result.text()).contains("PROJECT_ADMIN_REQUIRED").doesNotContain("\"ok\"");
    }

    @Test
    void rejectionUsesTheApplicationIdAndReportsIt() {
        AgentEntity rejected = pending(TestIds.next());
        rejected.setStatus(AgentEntity.STATUS_REJECTED);
        when(applications.reject(actor, projectId, rejected.getId(), confirmationId)).thenReturn(rejected);

        ToolOutput result = tools.rejectAgentApplication(rejected.getId().toString());

        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
                .contains("applicationId=" + rejected.getId(), "status=REJECTED")
                .doesNotContain("\"ok\"");
        verify(applications).reject(actor, projectId, rejected.getId(), confirmationId);
    }

    private AgentEntity pending(Long agentId) {
        AgentEntity application = new AgentEntity();
        application.setId(agentId);
        application.setProjectId(projectId);
        application.setName("评审助手");
        application.setDescription("负责代码评审");
        application.setSystemPrompt("你负责评审 Pull Request");
        application.setStatus(AgentEntity.STATUS_PENDING);
        return application;
    }
}
