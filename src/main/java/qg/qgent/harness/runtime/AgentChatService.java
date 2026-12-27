package qg.qgent.harness.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.briefing.BriefingService.Scope;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.runtime.ConversationToolFactory.ConversationTools;
import qg.qgent.harness.runtime.MentionQueue.PendingMention;
import qg.qgent.harness.runtime.MentionQueue.TopicAgent;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.sandbox.service.SandboxSessionManager;

import java.util.*;
import java.util.concurrent.Executor;

/**
 * Starts the run of one project Agent and coordinates its temporary, one-level child conversations.
 */
@Service
public class AgentChatService {
    private static final Logger log = LoggerFactory.getLogger(AgentChatService.class);
    private final AgentLoop loop;
    private final BriefingService briefing;
    private final MessageService messages;
    private final AgentRunService runService;
    private final AgentStreamService streams;
    private final SandboxSessionManager sessions;
    private final AgentService agents;
    private final ProjectAccessService access;
    private final Executor childExecutor;
    private final int maxSubagents;
    private final HarnessMetrics metrics;
    private final ConversationToolFactory toolFactory;
    private final MentionQueue mentions = new MentionQueue();

    public AgentChatService(
        AgentLoop loop,
        BriefingService briefing,
        MessageService messages,
        AgentRunService runService,
        AgentStreamService streams,
        SandboxSessionManager sessions,
        AgentService agents,
        ProjectAccessService access,
        @Qualifier("agentSubagentExecutor") Executor childExecutor,
        @Value("${app.agent.max-subagents:8}") int maxSubagents,
        HarnessMetrics metrics,
        ConversationToolFactory toolFactory) {
        if (maxSubagents < 1) throw new IllegalArgumentException("max-subagents 必须大于 0");
        this.loop = loop;
        this.briefing = briefing;
        this.messages = messages;
        this.runService = runService;
        this.streams = streams;
        this.sessions = sessions;
        this.agents = agents;
        this.access = access;
        this.childExecutor = childExecutor;
        this.maxSubagents = maxSubagents;
        this.metrics = metrics;
        this.toolFactory = toolFactory;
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
     * 仅首个占槽的调用返回可执行任务，其余同键消息入队等待当前或后续运行。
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
     * 私聊里用户直接发来的消息：不需要提及，也只会回给这条会话的双方；
     * 与 Topic 提及共用按 (conversationId, agentId) 占槽的追加队列，避免运行中连发并发起多个根运行。
     */
    public void replyToDirectMessage(DirectMessageSentEvent event, String instruction) {
        Runnable worker = admitDirectMessage(event, instruction);
        if (worker != null) {
            worker.run();
        }
    }

    /**
     * 在事件源头同步完成私聊 (conversationId, agentId) 准入与入队；
     * 仅首个占槽的调用返回可执行任务，其余同会话消息追加进当前运行或排队等待下一次运行。
     */
    public Runnable admitDirectMessage(DirectMessageSentEvent event, String instruction) {
        MessageSentEvent synthetic =
            new MessageSentEvent(
                event.actor(),
                event.projectId(),
                event.conversationId(),
                event.messageId(),
                event.sequenceNo(),
                "USER",
                event.actor(),
                List.of());
        return mentions.admit(
            synthetic, event.agentId(), instruction, true, this::replyToClaimedDirectMessage);
    }

    private void replyToClaimedDirectMessage(PendingMention mention, TopicAgent key) {
        MessageSentEvent event = mention.event();
        reply(
            new TaskRun(
                mention.agentId(),
                event.projectId(),
                event.topicId(),
                event.actor(),
                event.messageId(),
                true,
                false,
                event.actor(),
                event.sequenceNo()),
            mention.instruction(),
            key);
    }

    private void reply(TaskRun task, String instruction, TopicAgent slotKey) {
        Outcome outcome = runTask(task, instruction, slotKey);
        if (outcome.status() == RunStatus.CANCELLED) {
            return;
        }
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
                instruction,
                loop.modelName());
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
                child -> callbacks(work, child, toolFactory.create(work, child, false)),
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
            ConversationTools tools = toolFactory.create(work, execution, true);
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
            try {
                RunStatus finalStatus = lifecycle.finish(root, status, resultText, rounds);
                if (slotKey != null) mentions.settleInRunQueue(slotKey, finalStatus == RunStatus.CANCELLED);
                metrics.runFinished(
                    true,
                    finalStatus,
                    loop.modelName(),
                    root.getRounds() == null ? rounds : root.getRounds(),
                    runStartNanos);
                sink.finished();
            } finally {
                runService.unregisterCancellationSignal(root.getId());
                Thread.interrupted();
                if (wasInterrupted) rootWorker.interrupt();
            }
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

}
