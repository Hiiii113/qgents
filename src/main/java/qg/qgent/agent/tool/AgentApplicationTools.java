package qg.qgent.agent.tool;

import org.springframework.http.HttpStatus;
import qg.qgent.agent.dto.AgentApplicationRequest;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;

import java.util.List;
import java.util.function.Supplier;

/**
 * 自定义 Agent 的申请与审批工具，只装配给主 Agent。
 * <p>
 * 申请由当前项目与操作者绑定；审批还绑定触发运行的管理员确认消息。
 */
public class AgentApplicationTools {

    private static final int MAX_SYSTEM_PROMPT_CHARS = 400;

    private final AgentApplicationService applications;
    private final Long actor;
    private final Long projectId;
    private final Long triggerMessageId;

    public AgentApplicationTools(
        AgentApplicationService applications, Long actor, Long projectId, Long triggerMessageId) {
        this.applications = applications;
        this.actor = actor;
        this.projectId = projectId;
        this.triggerMessageId = triggerMessageId;
    }

    /**
     * 帮成员起草并向项目管理员提交自定义 Agent 申请；提交后仍待审批，不能使用。
     */
    @Tool(
        name = "submit_agent_application",
        description =
            "Submit a custom Agent application for project admin approval. "
                + "Confirm name, description, and systemPrompt with the user first (avatarUrl optional). "
                + "After submitting, summarize the details for the user and note it stays pending until a project admin approves.")
    public ToolOutput submitAgentApplication(
        @ToolParam(description = "Agent name (max 120 chars)") String name,
        @ToolParam(description = "Optional role description", required = false) String description,
        @ToolParam(description = "Agent system prompt defining identity, responsibilities, and collaboration style")
        String systemPrompt,
        @ToolParam(description = "Optional avatar URL", required = false) String avatarUrl) {
        if (name == null || name.isBlank() || systemPrompt == null || systemPrompt.isBlank()) {
            return ToolOutput.error("INVALID_ARGUMENT", "name and systemPrompt must not be blank");
        }
        return call(() -> {
            AgentApplicationRequest request = new AgentApplicationRequest(name, description, systemPrompt, avatarUrl == null || avatarUrl.isBlank() ? null : avatarUrl);
            AgentEntity application = applications.apply(actor, projectId, request);
            return ToolOutput.ok(
                "Submitted agent application (applicationId="
                    + application.getId()
                    + ", status="
                    + application.getStatus()
                    + ").");
        });
    }

    /**
     * 取出项目里全部待审批申请，交给模型自己组织给管理员的说明。
     * <p>
     * 只读：申请与审批都不依赖哪条消息先发出，管理员按 applicationId 审批。
     */
    @ParallelTool
    @Tool(
        name = "list_pending_agent_applications",
        description =
            "List all pending custom Agent applications in this project (applicationId, name, description, and systemPrompt excerpt truncated at 400 chars). "
                + "Ask the admin to send exactly @Qgent /agent-application approve <applicationId> or "
                + "@Qgent /agent-application reject <applicationId> in the default Topic.")
    public ToolOutput listPendingAgentApplications() {
        return call(() -> {
            List<AgentEntity> pending = applications.pendingApplications(actor, projectId);
            if (pending.isEmpty()) {
                return ToolOutput.ok("No pending agent applications.");
            }
            StringBuilder out = new StringBuilder();
            out.append("Pending agent applications (").append(pending.size()).append("):");
            for (AgentEntity application : pending) {
                out.append("\n- applicationId=")
                    .append(application.getId())
                    .append(" name=")
                    .append(application.getName());
                if (application.getDescription() != null && !application.getDescription().isBlank()) {
                    out.append("\n  description: ").append(application.getDescription());
                }
                String systemPrompt =
                    application.getSystemPrompt() == null ? "" : application.getSystemPrompt();
                if (!systemPrompt.isEmpty()) {
                    boolean truncated = systemPrompt.length() > MAX_SYSTEM_PROMPT_CHARS;
                    out.append("\n  systemPrompt: ").append(excerpt(systemPrompt));
                    if (truncated) {
                        out.append(" [truncated]");
                    }
                }
            }
            return ToolOutput.ok(out.toString());
        });
    }

    /**
     * 管理员同意后按申请 ID 审批通过；管理员身份与申请状态由服务端核验。
     */
    @Tool(
        name = "approve_agent_application",
        description =
            "Approve a pending custom Agent application when the project admin's triggering message in the "
                + "default Topic is @Qgent /agent-application approve <applicationId>.")
    public ToolOutput approveAgentApplication(
        @ToolParam(description = "Pending applicationId from list_pending_agent_applications")
        String applicationId) {
        return call(() -> {
            AgentEntity agent = applications.approve(actor, projectId, parseId(applicationId), triggerMessageId);
            return ToolOutput.ok(
                "Approved agent application (applicationId="
                    + agent.getId()
                    + ", status="
                    + agent.getStatus()
                    + ").");
        });
    }

    /**
     * 管理员拒绝申请；被拒绝的申请不能激活，也不再占用项目 Agent 数量上限。
     */
    @Tool(
        name = "reject_agent_application",
        description =
            "Reject a pending custom Agent application when the project admin's triggering message in the "
                + "default Topic is @Qgent /agent-application reject <applicationId>.")
    public ToolOutput rejectAgentApplication(
        @ToolParam(description = "Pending applicationId from list_pending_agent_applications")
        String applicationId) {
        return call(() -> {
            AgentEntity agent = applications.reject(actor, projectId, parseId(applicationId), triggerMessageId);
            return ToolOutput.ok(
                "Rejected agent application (applicationId="
                    + agent.getId()
                    + ", status="
                    + agent.getStatus()
                    + ").");
        });
    }

    private static String excerpt(String systemPrompt) {
        return systemPrompt.length() <= MAX_SYSTEM_PROMPT_CHARS
            ? systemPrompt
            : systemPrompt.substring(0, MAX_SYSTEM_PROMPT_CHARS) + "...";
    }

    private Long parseId(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST, "AGENT_APPLICATION_ID_INVALID", "Invalid applicationId");
        }
    }

    private ToolOutput call(Supplier<ToolOutput> action) {
        return ToolErrors.execute(
            "AGENT_APPLICATION_UNAVAILABLE", "Agent application operation failed", action);
    }
}
