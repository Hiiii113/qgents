package qg.qgent.harness.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.service.SkillService;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

import java.util.concurrent.Executor;

/** Shared wiring for public run-entry tests with controllable boundary dependencies. */
public final class AgentChatFixtures {
    private AgentChatFixtures() {}

    public static AgentChatService create(
        GitHubCapability github,
        SandboxCommands workspaceCommands,
        WorkspaceService workspaces,
        WorkspaceRepositoryService repositories,
        AgentLoop loop,
        ObjectMapper json,
        BriefingService briefing,
        SkillService skills,
        ChatHistoryService history,
        MessageService messages,
        AgentRunService runService,
        AgentStreamService streams,
        SandboxSessionManager sessions,
        SandboxFiles files,
        AttachmentService attachments,
        ProjectMemoryService memories,
        TopicMemoryService topicMemory,
        AgentMemoryService agentMemories,
        AgentService agents,
        AgentApplicationService agentApplications,
        ProjectAccessService access,
        McpToolCallbacks mcp,
        Executor childExecutor,
        int maxSubagents,
        HarnessMetrics metrics,
        AgentPlanService plans) {
        var tools = new ConversationToolFactory(
            github,
            workspaceCommands,
            workspaces,
            repositories,
            loop,
            json,
            briefing,
            skills,
            history,
            messages,
            runService,
            streams,
            sessions,
            files,
            attachments,
            memories,
            topicMemory,
            agentMemories,
            agentApplications,
            mcp,
            plans);
        return new AgentChatService(loop, briefing, messages, runService, streams, sessions,
            agents, access, childExecutor, maxSubagents, metrics, tools);
    }
}
