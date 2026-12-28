package qg.qgent.harness.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.tool.AgentApplicationTools;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.tool.ReadAttachmentTool;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.tool.ChatHistorySearchTool;
import qg.qgent.chat.tool.DirectMessageTool;
import qg.qgent.chat.tool.TopicMessageTool;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.github.tool.GitHubTools;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ReadAgentPlanTool;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.harness.tool.UpdatePlanTool;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.tool.MemoryTools;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.sandbox.tool.CodingTools;
import qg.qgent.skill.service.SkillService;
import qg.qgent.skill.tool.ActivateSkillTool;
import qg.qgent.skill.tool.SaveSkillTool;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;
import qg.qgent.workspace.tool.WorkspaceTools;

import java.util.*;

/** Assembles per-conversation tools and refreshes their MCP catalog between rounds. */
@Component
@RequiredArgsConstructor
final class ConversationToolFactory {
    // 审批工具只在真实发送者是项目管理员时挂载；子 Agent 不挂载任何申请审批工具。
    private static final Set<String> ADMIN_APPLICATION_TOOLS =
        Set.of(
            "list_pending_agent_applications",
            "approve_agent_application",
            "reject_agent_application");
    private final GitHubCapability github;
    private final SandboxCommands workspaceCommands;
    private final WorkspaceService workspaces;
    private final WorkspaceRepositoryService repositories;
    private final AgentLoop loop;
    private final ObjectMapper json;
    private final BriefingService briefing;
    private final SkillService skills;
    private final ChatHistoryService history;
    private final MessageService messages;
    private final AgentRunService runService;
    private final AgentStreamService streams;
    private final SandboxSessionManager sessions;
    private final SandboxFiles files;
    private final AttachmentService attachments;
    private final ProjectMemoryService memories;
    private final TopicMemoryService topicMemory;
    private final AgentMemoryService agentMemories;
    private final AgentApplicationService agentApplications;
    private final McpToolCallbacks mcp;
    private final AgentPlanService plans;

    ConversationTools create(WorkContext work, ChildRuns.Execution execution, boolean canDelegate) {
        return work.toolsets.computeIfAbsent(execution.run.getId(),
            ignored -> new ConversationTools(work, execution, canDelegate));
    }

    /**
     * Per-run tools keep workspace selection, directory and delegation capability local to that conversation.
     */
    final class ConversationTools {
        private final WorkContext work;
        private final List<ToolCallback> baseTools;
        private List<ToolCallback> availableTools;
        private long mcpEpoch;

        private ConversationTools(
            WorkContext work, ChildRuns.Execution execution, boolean canDelegate) {
            this.work = work;
            ActivateSkillTool skillTool =
                new ActivateSkillTool(
                    skills,
                    work.actorId,
                    work.projectId);
            ChatHistorySearchTool historyTool =
                new ChatHistorySearchTool(
                    history,
                    work.actorId,
                    work.projectId,
                    work.topicId);
            ReadAttachmentTool attachmentTools =
                new ReadAttachmentTool(
                    attachments,
                    work.actorId,
                    work.projectId,
                    execution.conversation::stageImage);
            MemoryTools memory = new MemoryTools(
                memories, topicMemory, agentMemories,
                work.actorId, work.projectId, work.direct ? null : work.topicId,
                work.agentId, canDelegate && !work.direct);
            // 申请只装配给主 Agent：子 Agent 不能替用户提交申请；审批工具再按真实发送者的管理员身份过滤。
            AgentApplicationTools applicationTools =
                canDelegate
                    ? new AgentApplicationTools(
                    agentApplications, work.actorId, work.projectId)
                    : null;
            TopicMessageTool topicMessageTool =
                canDelegate && !work.direct
                    ? new TopicMessageTool(
                        messages,
                        () -> briefing.topicMembers(work.actorId, work.projectId, work.topicId),
                        work.actorId,
                        work.topicId,
                        work.agentId)
                    : null;
            DirectMessageTool directMessageTool =
                canDelegate && work.direct
                    ? new DirectMessageTool(messages, work.topicId, work.agentId)
                    : null;
            UpdatePlanTool updatePlanTool =
                canDelegate
                    ? new UpdatePlanTool(
                        plans,
                        work.projectId,
                        work.topicId,
                        work.agentId,
                        updated -> streams.planUpdated(work.rootRunId, updated))
                    : null;
            ReadAgentPlanTool readAgentPlanTool =
                !work.direct
                    ? new ReadAgentPlanTool(plans, work.projectId, work.topicId)
                    : null;
            WorkSession session =
                new WorkspaceSession(
                    work,
                    execution,
                    workspaces,
                    sessions,
                    runService,
                    workspace -> streams.workspaceChanged(work.rootRunId, workspace));
            GitHubTools githubTools = github.tools(work.actorId, work.projectId, session);
            WorkspaceTools workspaceTools =
                new WorkspaceTools(
                    work.actorId,
                    work.projectId,
                    work.topicId,
                    workspaces,
                    repositories,
                    workspaceCommands,
                    session);
            CodingTools codingTools = new CodingTools(work.actorId, work.projectId, session, files);
            ToolRegistry registry = new ToolRegistry(json);
            if (canDelegate) {
                registry.register(
                    new SubagentTools(work, execution, session, workspaces, briefing, loop, runService));
            }
            registry.register(
                skillTool,
                new SaveSkillTool(skills, work.actorId, work.projectId),
                historyTool,
                attachmentTools,
                memory,
                workspaceTools,
                githubTools,
                codingTools);
            if (applicationTools != null) registry.register(applicationTools);
            if (topicMessageTool != null) registry.register(topicMessageTool);
            if (directMessageTool != null) registry.register(directMessageTool);
            if (updatePlanTool != null) registry.register(updatePlanTool);
            if (readAgentPlanTool != null) registry.register(readAgentPlanTool);
            List<ToolCallback> available = new ArrayList<>(registry.callbacks());
            if (!work.projectAdmin)
                available.removeIf(
                    callback -> ADMIN_APPLICATION_TOOLS.contains(callback.name()));
            this.baseTools = List.copyOf(available);
            this.mcpEpoch = mcp.catalogEpoch();
            List<ToolCallback> initial = new ArrayList<>(baseTools);
            initial.addAll(mcp.forRun(work.projectId, work.agentId, work.actorId));
            this.availableTools = List.copyOf(initial);
        }

        synchronized List<ToolCallback> callbacks() {
            long epoch = mcp.catalogEpoch();
            if (epoch != mcpEpoch) {
                List<ToolCallback> refreshed = new ArrayList<>(baseTools);
                refreshed.addAll(mcp.forRun(work.projectId, work.agentId, work.actorId));
                availableTools = List.copyOf(refreshed);
                mcpEpoch = epoch;
            }
            return availableTools;
        }
    }
}
