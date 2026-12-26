package qg.qgent.harness.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.agent.tool.AgentApplicationTools;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.tool.ReadAttachmentTool;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.tool.ChatHistorySearchTool;
import qg.qgent.chat.tool.DirectMessageTool;
import qg.qgent.chat.tool.TopicMessageTool;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.github.tool.GitHubTools;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.briefing.BriefingService.Scope;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.runtime.MentionQueue.PendingMention;
import qg.qgent.harness.runtime.MentionQueue.TopicAgent;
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
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.sandbox.tool.CodingTools;
import qg.qgent.skill.service.SkillService;
import qg.qgent.skill.tool.ActivateSkillTool;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;
import qg.qgent.workspace.tool.WorkspaceTools;

import java.util.*;
import java.util.concurrent.Executor;

/**
 * Starts the run of one project Agent and coordinates its temporary, one-level child conversations.
 */
@Service
public class AgentChatService {
    private static final Logger log = LoggerFactory.getLogger(AgentChatService.class);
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
    private final AgentService agents;
    private final AgentApplicationService agentApplications;
    private final ProjectAccessService access;
    private final McpToolCallbacks mcp;
    private final Executor childExecutor;
    private final int maxSubagents;
    private final HarnessMetrics metrics;
    private final AgentPlanService plans;
    private final MentionQueue mentions = new MentionQueue();

    @Autowired
    public AgentChatService(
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
        @Qualifier("agentSubagentExecutor") Executor childExecutor,
        @Value("${app.agent.max-subagents:8}") int maxSubagents,
        HarnessMetrics metrics,
        AgentPlanService plans) {
        if (maxSubagents < 1) throw new IllegalArgumentException("max-subagents 必须大于 0");
        this.github = github;
        this.workspaceCommands = workspaceCommands;
        this.workspaces = workspaces;
        this.repositories = repositories;
        this.loop = loop;
        this.json = json;
        this.briefing = briefing;
        this.skills = skills;
        this.history = history;
        this.messages = messages;
        this.runService = runService;
        this.streams = streams;
        this.sessions = sessions;
        this.files = files;
        this.attachments = attachments;
        this.memories = memories;
        this.topicMemory = topicMemory;
        this.agentMemories = agentMemories;
        this.agents = agents;
        this.agentApplications = agentApplications;
        this.access = access;
        this.mcp = mcp;
        this.childExecutor = childExecutor;
        this.maxSubagents = maxSubagents;
        this.metrics = metrics;
        this.plans = plans;
    }

    /**
     * Runs one conversation for a committed @Agent message and replies as that same Agent.
     */
    public void replyToMention(MessageSentEvent event, Long agentId, String instruction) {
        Runnable worker = admitMention(event, agentId, instruction);
        if (worker != null) {
            worker.run();
        }
    }

    /**
     * 在事件源头同步完成 (topicId, agentId) 准入与入队，避免异步线程调度打乱消息顺序；
     * 仅首个占槽的调用返回可执行任务，其余同键消息直接入队由当前运行消费。
     */
    public Runnable admitMention(MessageSentEvent event, Long agentId, String instruction) {
        return mentions.admit(event, agentId, instruction, this::replyToClaimedMention);
    }

    private void replyToClaimedMention(PendingMention mention, TopicAgent key) {
        MessageSentEvent event = mention.event();
        Long triggerSenderId = event.senderId() != null
            ? event.senderId()
            : (event.isAgentSender() ? null : event.actor());
        reply(
            new TaskRun(
                mention.agentId(), event.projectId(), event.topicId(), event.actor(),
                event.messageId(), false, event.isAgentSender(), triggerSenderId, event.sequenceNo()),
            mention.instruction(),
            key);
    }

    /**
     * 私聊里用户直接发来的消息：不需要提及，也只会回给这条会话的双方。
     */
    public void replyToDirectMessage(DirectMessageSentEvent event, String instruction) {
        reply(
            new TaskRun(
                event.agentId(),
                event.projectId(),
                event.conversationId(),
                event.actor(),
                event.messageId(),
                true,
                false,
                event.actor(),
                event.sequenceNo()),
            instruction,
            null);
    }

    private void reply(TaskRun task, String instruction, TopicAgent slotKey) {
        Outcome outcome = runTask(task, instruction, slotKey);
        String clientMessageId = "qgent-reply:" + outcome.runId();
        if (task.direct()) {
            MessageSendRequest reply =
                new MessageSendRequest("TEXT", Map.of("text", outcome.text()), null, task.triggerMessageId(), clientMessageId);
            messages.replyInConversation(task.agentId(), task.topicId(), reply);
            return;
        }
        String text = outcome.text();
        if (outcome.status() == RunStatus.SUCCEEDED && text != null && text.contains("<@")) {
            TopicReplyMentions.Resolved resolved =
                TopicReplyMentions.resolve(
                    text, briefing.topicMembers(task.actorId(), task.projectId(), task.topicId()));
            if (!resolved.mentions().isEmpty()) {
                MessageSendRequest reply =
                    new MessageSendRequest("TEXT", Map.of("text", resolved.text()), resolved.mentions(), task.triggerMessageId(), clientMessageId);
                messages.sendAsAgent(task.agentId(), task.topicId(), task.actorId(), reply);
                return;
            }
            text = resolved.text();
        }
        MessageSendRequest reply =
            new MessageSendRequest("TEXT", Map.of("text", text), null, task.triggerMessageId(), clientMessageId);
        messages.sendAsAgent(task.agentId(), task.topicId(), reply);
    }

    /**
     * 共享运行入口：供聊天适配层与离线评测共用，只负责执行并收尾根运行，不向聊天投递回复消息。
     */
    public Outcome runTask(TaskRun task, String instruction) {
        return runTask(task, instruction, null);
    }

    private Outcome runTask(TaskRun task, String instruction, TopicAgent slotKey) {
        // 未启用或不属于本项目的 Agent 不产生运行，也不产生回复。
        AgentEntity agent = agents.requireActiveProjectAgent(task.projectId(), task.agentId());
        boolean projectAdmin =
            !task.triggeredByAgent() && access.isProjectAdmin(task.projectId(), task.actorId());
        AgentRunEntity root =
            runService.startRoot(
                task.agentId(),
                task.projectId(),
                task.topicId(),
                task.triggerMessageId(),
                task.actorId(),
                instruction);
        if (loop.modelName() != null && !loop.modelName().isBlank()) {
            root.setModelName(loop.modelName());
            runService.save(root);
        }
        RunStreamSink sink = streams.sink(root);
        WorkContext work =
            new WorkContext(
                task.actorId(),
                task.projectId(),
                task.topicId(),
                task.agentId(),
                agent,
                root.getId(),
                task.direct(),
                projectAdmin);
        RunLifecycle lifecycle = new RunLifecycle(runService, sessions, work);
        work.children =
            new ChildRuns(
                root.getId(),
                maxSubagents,
                childExecutor,
                runService,
                lifecycle,
                work::isCancelled,
                loop,
                child -> callbacks(work, child, conversationTools(work, child, false)),
                streams::sink,
                metrics);
        ChildRuns children = work.children;
        Thread rootWorker = Thread.currentThread();
        boolean wasInterrupted = rootWorker.isInterrupted();
        runService.registerCancellationSignal(root.getId(), () -> lifecycle.cancelled(root));
        long runStartNanos = metrics.runStarted(true);
        RunStatus status = RunStatus.FAILED;
        String resultText = "Agent 执行失败，请稍后重试";
        int rounds = 0;
        try {
            String input =
                briefing.userMessage(
                    new BriefingService.UserBriefingRequest(
                        task.actorId(),
                        task.projectId(),
                        task.topicId(),
                        task.agentId(),
                        Scope.ROOT,
                        task.direct(),
                        task.triggerMessageId(),
                        loop.modelName(),
                        null,
                        taskSource(task),
                        instruction));
            ModelMessage.UserMessage user = new ModelMessage.UserMessage(input);
            AgentLoop.Conversation conversation =
                loop.conversation(
                    briefing.systemPrompt(
                        agent,
                        task.actorId(),
                        task.projectId(),
                        Scope.ROOT,
                        task.direct(),
                        projectAdmin),
                    List.of(user));
            ChildRuns.Execution execution = new ChildRuns.Execution(root, conversation, null);
            ConversationTools tools = conversationTools(work, execution, true);
            AgentLoop.UpdateSource updateSource =
                slotKey == null ? children.updates() : mentions.combinedUpdates(children.updates(), slotKey);
            AgentLoop.Result result =
                loop.run(
                    root.getId(),
                    conversation,
                    () -> callbacks(work, execution, tools),
                    work::isCancelled,
                    updateSource,
                    sink);
            status = result.success() ? RunStatus.SUCCEEDED : RunStatus.FAILED;
            resultText = result.text();
            rounds = result.rounds();
            root.setFailureCode(result.failureCode());
            root.addMetrics(result.metrics(), loop.modelName());
        } catch (RuntimeException exception) {
            boolean cancelled = work.isCancelled();
            status = cancelled ? RunStatus.CANCELLED : RunStatus.FAILED;
            resultText = failure(exception);
            if (!cancelled) root.setFailureCode(FailureCode.AGENT_FAILURE);
            // 未分类异常也要结算已执行轮次与累计用量；子运行用量由 RunLifecycle 汇总，避免重复记账。
            if (exception instanceof LoopFailure failure) {
                rounds = failure.snapshot().rounds();
                root.addMetrics(failure.snapshot().metrics(), loop.modelName());
            }
        } finally {
            if (slotKey != null) mentions.enterFinishing(slotKey);
            RunStatus finalStatus = lifecycle.finish(root, status, resultText, rounds);
            if (slotKey != null) mentions.settleInRunQueue(slotKey, finalStatus == RunStatus.CANCELLED);
            metrics.runFinished(
                true,
                finalStatus,
                loop.modelName(),
                root.getRounds() == null ? rounds : root.getRounds(),
                runStartNanos);
            // finishRoot 在并发取消时可能把运行改为 CANCELLED，终态事件以记录为准。
            sink.finished();
            runService.unregisterCancellationSignal(root.getId());
            Thread.interrupted();
            if (wasInterrupted) rootWorker.interrupt();
        }
        AgentLoop.Metrics totalMetrics =
            new AgentLoop.Metrics(
                root.getPromptTokens() == null ? 0L : root.getPromptTokens(),
                root.getCompletionTokens() == null ? 0L : root.getCompletionTokens(),
                root.getCachedTokens() == null ? 0L : root.getCachedTokens(),
                root.getReasoningTokens() == null ? 0L : root.getReasoningTokens(),
                root.getTtftMs(),
                root.getModelTimeMs() == null ? 0L : root.getModelTimeMs(),
                root.getToolTimeMs() == null ? 0L : root.getToolTimeMs(),
                root.getToolCalls() == null ? 0 : root.getToolCalls(),
                root.getFailedToolCalls() == null ? 0 : root.getFailedToolCalls());
        log.info(
            "agent run finalized runId={} agentId={} status={} rounds={} promptTokens={} cachedTokens={} cacheHitRate={}",
            root.getId(),
            root.getAgentId(),
            root.getStatus(),
            root.getRounds(),
            totalMetrics.promptTokens(),
            totalMetrics.cachedTokens(),
            root.cacheHitRate());
        return new Outcome(
            root.getId(),
            root.getStatus(),
            answer(root),
            root.getRounds() == null ? rounds : root.getRounds(),
            totalMetrics);
    }

    public record TaskRun(
        Long agentId,
        Long projectId,
        Long topicId,
        Long actorId,
        Long triggerMessageId,
        boolean direct,
        boolean triggeredByAgent,
        Long triggerSenderId,
        Long triggerSequenceNo) {

        public static TaskRun forTask(
            Long agentId, Long projectId, Long topicId, Long actorId, boolean direct) {
            return new TaskRun(
                agentId, projectId, topicId, actorId, null, direct, false, actorId, null);
        }
    }

    public record Outcome(
        Long runId, RunStatus status, String text, int rounds, AgentLoop.Metrics metrics) {}

    private List<ToolCallback> callbacks(
        WorkContext work, ChildRuns.Execution execution, ConversationTools tools) {
        if (work.isCancelled() || execution.isStopRequested())
            throw new IllegalStateException("Agent 运行已取消");
        return tools.callbacks();
    }

    private ConversationTools conversationTools(
        WorkContext work, ChildRuns.Execution execution, boolean canDelegate) {
        return (ConversationTools)
            work.toolsets.computeIfAbsent(
                execution.run.getId(),
                ignored -> new ConversationTools(work, execution, canDelegate));
    }

    private BriefingService.TaskSource taskSource(TaskRun task) {
        if (task.triggerMessageId() == null) {
            return BriefingService.TaskSource.task(
                task.direct(), task.triggeredByAgent(), task.triggerSenderId());
        }
        if (task.direct()) {
            return BriefingService.TaskSource.directMessage(
                task.triggerSenderId(), task.triggerMessageId(), task.triggerSequenceNo());
        }
        return BriefingService.TaskSource.topicMention(
            task.triggeredByAgent(),
            task.triggerSenderId(),
            task.triggerMessageId(),
            task.triggerSequenceNo());
    }

    private String answer(AgentRunEntity root) {
        return root.getResult() == null ? "Agent 本次运行未返回文本" : root.getResult();
    }

    private String failure(RuntimeException exception) {
        String message = exception.getMessage();
        return "Agent 执行失败：" + (message == null || message.isBlank() ? "请稍后重试" : message);
    }

    /**
     * Per-run tools keep workspace selection, directory and delegation capability local to that conversation.
     */
    private class ConversationTools {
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
            CodingTools codingTools = new CodingTools(session, files);
            ToolRegistry registry = new ToolRegistry(json);
            if (canDelegate) {
                registry.register(
                    new SubagentTools(work, execution, session, workspaces, briefing, loop, runService));
            }
            registry.register(
                skillTool,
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

        private synchronized List<ToolCallback> callbacks() {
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
