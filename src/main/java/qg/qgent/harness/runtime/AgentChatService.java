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
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ReadAgentPlanTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Starts the run of one project Agent and coordinates its temporary, one-level child conversations.
 */
@Service
public class AgentChatService {
    private static final Logger log = LoggerFactory.getLogger(AgentChatService.class);
    private static final Set<String> CHILD_CONTROL_TOOLS =
        Set.of(
            "start_subagent",
            "wait_subagent",
            "get_subagent_result",
            "message_subagent",
            "stop_subagent",
            "cancel_agent");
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
    private final TopicMemoryService groupMemory;
    private final AgentMemoryService agentMemories;
    private final AgentService agents;
    private final AgentApplicationService agentApplications;
    private final ProjectAccessService access;
    private final McpToolCallbacks mcp;
    private final Executor childExecutor;
    private final int maxSubagents;
    private final HarnessMetrics metrics;
    private final AgentPlanService plans;
    private final Map<TopicAgent, MentionSlot> mentionSlots = new ConcurrentHashMap<>();
    private final AtomicLong mentionArrivalSeq = new AtomicLong();

    private record TopicAgent(Long topicId, Long agentId) {}

    private enum SlotState {
        RUNNING,
        FINISHING
    }

    private record PendingMention(
        MessageSentEvent event, Long agentId, String instruction, long arrivalOrder) {
        private static final Comparator<PendingMention> ORDER =
            Comparator.comparing(
                    (PendingMention m) -> m.event().sequenceNo(),
                    Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(PendingMention::arrivalOrder);
    }

    private static final class MentionSlot {
        private SlotState state = SlotState.RUNNING;
        private final Set<Long> seenMessageIds = new HashSet<>();
        private final PriorityQueue<PendingMention> inRunQueue =
            new PriorityQueue<>(PendingMention.ORDER);
        private final PriorityQueue<PendingMention> nextRunQueue =
            new PriorityQueue<>(PendingMention.ORDER);
    }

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
        TopicMemoryService groupMemory,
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
        this.groupMemory = groupMemory;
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
        TopicAgent key = new TopicAgent(event.topicId(), agentId);
        PendingMention incoming =
            new PendingMention(event, agentId, instruction, mentionArrivalSeq.incrementAndGet());
        if (!claimOrEnqueue(key, incoming)) {
            return null;
        }
        return () -> runClaimed(key, incoming);
    }

    private void runClaimed(TopicAgent key, PendingMention incoming) {
        PendingMention current = incoming;
        RuntimeException firstFailure = null;
        try {
            while (current != null) {
                try {
                    Long triggerSenderId =
                        current.event().senderId() != null
                            ? current.event().senderId()
                            : (current.event().isAgentSender() ? null : current.event().actor());
                    reply(
                        new TaskRun(
                            current.agentId(),
                            current.event().projectId(),
                            current.event().topicId(),
                            current.event().actor(),
                            current.event().messageId(),
                            false,
                            current.event().isAgentSender(),
                            triggerSenderId,
                            current.event().sequenceNo()),
                        current.instruction(),
                        key);
                } catch (RuntimeException exception) {
                    log.error(
                        "topic agent run failed, topicId={}, agentId={}, messageId={}",
                        current.event().topicId(),
                        current.agentId(),
                        current.event().messageId(),
                        exception);
                    if (firstFailure == null) {
                        firstFailure = exception;
                    } else {
                        firstFailure.addSuppressed(exception);
                    }
                    enterFinishing(key);
                    settleInRunQueue(key, false);
                }
                current = nextRunOrRelease(key);
            }
        } finally {
            if (current != null) {
                mentionSlots.remove(key);
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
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
        MessageSendRequest reply = new MessageSendRequest();
        reply.setType("TEXT");
        reply.setReplyToId(task.triggerMessageId());
        reply.setClientMessageId("qgent-reply:" + outcome.runId());
        if (task.direct()) {
            reply.setContent(Map.of("text", outcome.text()));
            messages.replyInConversation(task.agentId(), task.topicId(), reply);
            return;
        }
        String text = outcome.text();
        if (outcome.status() == RunStatus.SUCCEEDED && text != null && text.contains("<@")) {
            TopicReplyMentions.Resolved resolved =
                TopicReplyMentions.resolve(
                    text, briefing.topicMembers(task.actorId(), task.projectId(), task.topicId()));
            reply.setContent(Map.of("text", resolved.text()));
            if (!resolved.mentions().isEmpty()) {
                reply.setMentions(resolved.mentions());
                messages.sendAsAgent(task.agentId(), task.topicId(), task.actorId(), reply);
                return;
            }
        } else {
            reply.setContent(Map.of("text", text));
        }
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
                slotKey == null ? children.updates() : combinedUpdates(children.updates(), slotKey);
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
            if (slotKey != null) enterFinishing(slotKey);
            RunStatus finalStatus = lifecycle.finish(root, status, resultText, rounds);
            if (slotKey != null) settleInRunQueue(slotKey, finalStatus == RunStatus.CANCELLED);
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

    private boolean claimOrEnqueue(TopicAgent key, PendingMention mention) {
        AtomicBoolean claimed = new AtomicBoolean();
        mentionSlots.compute(
            key,
            (ignored, current) -> {
                if (current == null) {
                    MentionSlot slot = new MentionSlot();
                    if (mention.event().messageId() != null) {
                        slot.seenMessageIds.add(mention.event().messageId());
                    }
                    claimed.set(true);
                    return slot;
                }
                if (mention.event().messageId() != null
                    && !current.seenMessageIds.add(mention.event().messageId())) {
                    return current;
                }
                if (current.state == SlotState.RUNNING) {
                    current.inRunQueue.add(mention);
                } else {
                    current.nextRunQueue.add(mention);
                }
                return current;
            });
        return claimed.get();
    }

    private AgentLoop.UpdateSource combinedUpdates(
        AgentLoop.UpdateSource childUpdates, TopicAgent slotKey) {
        return new AgentLoop.UpdateSource() {
            @Override
            public List<ModelMessage> drain() {
                List<ModelMessage> combined = new ArrayList<>(childUpdates.drain());
                combined.addAll(drainInRunMentions(slotKey));
                return combined;
            }

            @Override
            public List<ModelMessage> awaitNext() {
                return childUpdates.awaitNext();
            }

            @Override
            public List<ModelMessage> tryFinishOrDrain() {
                List<ModelMessage> childMessages = childUpdates.drain();
                if (!childMessages.isEmpty()) {
                    List<ModelMessage> combined = new ArrayList<>(childMessages);
                    combined.addAll(drainInRunMentions(slotKey));
                    return combined;
                }
                return tryFinishOrDrainMentions(slotKey);
            }
        };
    }

    private List<ModelMessage> drainInRunMentions(TopicAgent key) {
        List<PendingMention> drained = new ArrayList<>();
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                while (!slot.inRunQueue.isEmpty()) {
                    drained.add(slot.inRunQueue.poll());
                }
                return slot;
            });
        return formatAppendedMentions(drained);
    }

    private List<ModelMessage> tryFinishOrDrainMentions(TopicAgent key) {
        List<PendingMention> drained = new ArrayList<>();
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (slot.state != SlotState.RUNNING) return slot;
                if (!slot.inRunQueue.isEmpty()) {
                    while (!slot.inRunQueue.isEmpty()) {
                        drained.add(slot.inRunQueue.poll());
                    }
                    return slot;
                }
                slot.state = SlotState.FINISHING;
                return slot;
            });
        return formatAppendedMentions(drained);
    }

    private void enterFinishing(TopicAgent key) {
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (slot.state == SlotState.RUNNING) {
                    slot.state = SlotState.FINISHING;
                }
                return slot;
            });
    }

    /**
     * 正常结束时把收尾前尚未消费的 inRunQueue 转入 nextRunQueue，确保并发到达的提及不丢失；
     * 主动取消时直接丢弃属于本次被停止运行的待消费追加，避免停止后立刻重启。
     */
    private void settleInRunQueue(TopicAgent key, boolean cancelled) {
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (cancelled) {
                    slot.inRunQueue.clear();
                } else {
                    while (!slot.inRunQueue.isEmpty()) {
                        slot.nextRunQueue.add(slot.inRunQueue.poll());
                    }
                }
                return slot;
            });
    }

    private PendingMention nextRunOrRelease(TopicAgent key) {
        AtomicReference<PendingMention> next = new AtomicReference<>();
        mentionSlots.computeIfPresent(
            key,
            (ignored, slot) -> {
                if (slot.nextRunQueue.isEmpty()) {
                    return null;
                }
                PendingMention first = slot.nextRunQueue.poll();
                while (!slot.nextRunQueue.isEmpty()) {
                    slot.inRunQueue.add(slot.nextRunQueue.poll());
                }
                slot.state = SlotState.RUNNING;
                next.set(first);
                return slot;
            });
        return next.get();
    }

    private List<ModelMessage> formatAppendedMentions(List<PendingMention> mentions) {
        if (mentions.isEmpty()) return List.of();
        StringBuilder text =
            new StringBuilder(
                "<appended_mentions source=\"topic_mention\">\n"
                    + "New @ mentions received during this run (in send order):\n");
        for (PendingMention mention : mentions) {
            if (mention.event().sequenceNo() != null) {
                text.append('[').append(mention.event().sequenceNo()).append("] ");
            }
            text.append(mentionSenderLabel(mention.event()));
            if (mention.event().messageId() != null) {
                text.append(" (message ID ").append(mention.event().messageId()).append(')');
            }
            text.append(": ").append(mention.instruction()).append('\n');
        }
        text.append("</appended_mentions>");
        return List.of(new ModelMessage.UserMessage(text.toString()));
    }

    private String mentionSenderLabel(MessageSentEvent event) {
        if (event.isAgentSender()) {
            return event.senderId() == null ? "AGENT" : "AGENT " + event.senderId();
        }
        Long userId = event.senderId() != null ? event.senderId() : event.actor();
        return userId == null ? "USER" : "USER " + userId;
    }

    private String answer(AgentRunEntity root) {
        return root.getResult() == null ? "Agent 本次运行未返回文本" : root.getResult();
    }

    private String failure(RuntimeException exception) {
        String message = exception.getMessage();
        return "Agent 执行失败：" + (message == null || message.isBlank() ? "请稍后重试" : message);
    }

    private Long requiredId(String value) {
        try {
            return Long.valueOf(value == null ? "" : value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid ID");
        }
    }

    private int bounded(Integer value, int fallback, int min, int max) {
        int result = value == null ? fallback : value;
        if (result < min || result > max)
            throw new IllegalArgumentException("Argument out of range: " + min + "-" + max);
        return result;
    }

    /**
     * Per-run tools keep workspace selection, directory and delegation capability local to that conversation.
     */
    public class ConversationTools {
        private final WorkContext work;
        private final ChildRuns.Execution execution;
        private final boolean canDelegate;
        private final ActivateSkillTool skills;
        private final ChatHistorySearchTool history;
        private final ReadAttachmentTool attachmentTools;
        private final MemoryTools memory;
        private final AgentApplicationTools applicationTools;
        private final GitHubTools githubTools;
        private final CodingTools codingTools;
        private final WorkspaceTools workspaceTools;
        private final WorkSession session;
        private final List<ToolCallback> baseTools;
        private List<ToolCallback> availableTools;
        private long mcpEpoch;

        private ConversationTools(
            WorkContext work, ChildRuns.Execution execution, boolean canDelegate) {
            this.work = work;
            this.execution = execution;
            this.canDelegate = canDelegate;
            this.skills =
                new ActivateSkillTool(
                    AgentChatService.this.skills,
                    work.actorId,
                    work.projectId);
            this.history =
                new ChatHistorySearchTool(
                    AgentChatService.this.history,
                    work.actorId,
                    work.projectId,
                    work.topicId);
            this.attachmentTools =
                new ReadAttachmentTool(
                    AgentChatService.this.attachments,
                    work.actorId,
                    work.projectId,
                    execution.conversation::stageImage);
            this.memory = new MemoryTools(
                memories, groupMemory, agentMemories,
                work.actorId, work.projectId, work.direct ? null : work.topicId,
                work.agentId, canDelegate && !work.direct);
            // 申请只装配给主 Agent：子 Agent 不能替用户提交申请；审批工具再按真实发送者的管理员身份过滤。
            this.applicationTools =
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
            this.session =
                new WorkspaceSession(
                    work,
                    execution,
                    workspaces,
                    sessions,
                    runService,
                    workspace -> streams.workspaceChanged(work.rootRunId, workspace));
            this.githubTools = github.tools(work.actorId, work.projectId, session);
            this.workspaceTools =
                new WorkspaceTools(
                    work.actorId,
                    work.projectId,
                    work.topicId,
                    workspaces,
                    repositories,
                    workspaceCommands,
                    session);
            this.codingTools = new CodingTools(session, files);
            ToolRegistry registry = new ToolRegistry(json);
            registry.register(
                this,
                skills,
                history,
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
            if (!canDelegate)
                available.removeIf(callback -> CHILD_CONTROL_TOOLS.contains(callback.name()));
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

        @Tool(
            name = "start_subagent",
            description =
                "Start an independent background subagent and return its runId immediately. "
                    + "Root Agent only; provide clear scope, context, and expected outcome.")
        public ToolOutput startSubagent(
            @ToolParam(description = "Subtask instruction and required context") String instruction,
            @ToolParam(
                description = "Optional initial workspaceId; inherits current selection if omitted",
                required = false)
            String workspaceId) {
            if (!canDelegate) {
                return ToolOutput.error("DELEGATION_NOT_ALLOWED", "Subagents cannot delegate further");
            }
            if (instruction == null || instruction.isBlank()) {
                return ToolOutput.error("INVALID_ARGUMENT", "instruction must not be blank");
            }
            Long selected =
                workspaceId == null || workspaceId.isBlank()
                    ? session.workspaceId()
                    : workspaces
                    .require(work.projectId, requiredId(workspaceId))
                    .getId();
            return work.children.start(
                execution.run,
                instruction,
                selected,
                text ->
                    loop.conversation(
                        briefing.systemPrompt(
                            work.agent,
                            work.actorId,
                            work.projectId,
                            Scope.CHILD,
                            work.direct,
                            false),
                        List.of(
                            new ModelMessage.UserMessage(
                                briefing.userMessage(
                                    new BriefingService.UserBriefingRequest(
                                        work.actorId,
                                        work.projectId,
                                        work.topicId,
                                        work.agentId,
                                        Scope.CHILD,
                                        work.direct,
                                        null,
                                        loop.modelName(),
                                        selected,
                                        BriefingService.TaskSource.subagent(work.agentId),
                                        text))))));
        }

        @Tool(
            name = "wait_subagent",
            description =
                "Wait up to 30 seconds for a subagent; returns current status on timeout so you can wait again.")
        public ToolOutput waitSubagent(
            @ToolParam(description = "Subagent runId from start_subagent") String runId,
            @ToolParam(description = "Wait seconds (0-30, default 10)", required = false)
                Integer waitSeconds) {
            return work.children.waitFor(runId, bounded(waitSeconds, 10, 0, 30));
        }

        @Tool(
            name = "get_subagent_result",
            description = "Read a subagent's current status and latest result without waiting.")
        public ToolOutput getSubagentResult(
            @ToolParam(description = "Subagent runId") String runId) {
            return work.children.status(runId, false);
        }

        @Tool(
            name = "message_subagent",
            description =
                "Send additional instructions to a subagent; queues into the active turn if busy, "
                    + "or resumes the prior conversation and tool context if finished.")
        public ToolOutput messageSubagent(
            @ToolParam(description = "Subagent runId") String runId,
            @ToolParam(description = "Follow-up instruction or context") String message) {
            return work.children.handoff(runId, message);
        }

        @Tool(
            name = "stop_subagent",
            description = "Stop a specific subagent without cancelling the root run or sibling subagents.")
        public ToolOutput stopSubagent(@ToolParam(description = "Subagent runId") String runId) {
            return work.children.stop(runId);
        }

        @Tool(
            name = "cancel_agent",
            description =
                "Cancel the root run started by a user message; cancellation propagates to its subagents.")
        public ToolOutput cancelAgent(
            @ToolParam(description = "Trigger user messageId") String messageId) {
            int cancelled =
                runService.cancel(
                    work.actorId,
                    work.projectId,
                    work.topicId,
                    requiredId(messageId));
            return ToolOutput.ok("Cancelled " + cancelled + " run(s).");
        }
    }
}
