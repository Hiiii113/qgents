package qg.qgent.harness.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.runtime.AgentChatService;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 将已提交的 Agent 提及适配为 Harness 运行；普通聊天和用户提及不调用模型。
 */
@Component
public class MessageSentListener {
    private static final Logger log = LoggerFactory.getLogger(MessageSentListener.class);

    private enum CommitState {
        PENDING,
        COMMITTED,
        ROLLED_BACK
    }

    private static final class PendingCommit {
        final MessageSentEvent event;
        CommitState state = CommitState.PENDING;

        PendingCommit(MessageSentEvent event) {
            this.event = event;
        }
    }

    private static final class TopicCommitQueue {
        final Deque<PendingCommit> entries = new ArrayDeque<>();
        boolean draining;
    }

    private final MessageMapper messageMapper;
    private final AgentChatService agentChatService;
    private final MessageService messageService;
    private final TopicService groupService;
    private final Executor topicAgentExecutor;
    private final Map<Long, TopicCommitQueue> commitQueues = new ConcurrentHashMap<>();

    public MessageSentListener(
        MessageMapper messageMapper,
        AgentChatService agentChatService,
        MessageService messageService,
        TopicService groupService,
        @Qualifier("topicAgentExecutor") Executor topicAgentExecutor) {
        this.topicAgentExecutor = topicAgentExecutor;
        this.messageMapper = messageMapper;
        this.agentChatService = agentChatService;
        this.messageService = messageService;
        this.groupService = groupService;
    }

    /**
     * 在事务持有 Topic 行锁（FOR UPDATE）期间按序登记提交槽位；提交后严格按登记顺序准入，
     * 防止并发事务的 AFTER_COMMIT 回调交错导致后序号消息抢先占槽，回滚则跳过并放行后续提交。
     */
    @EventListener
    public void onMessageSent(MessageSentEvent event) {
        List<Mention> mentions = event.mentions();
        if (mentions == null
            || mentions.stream().noneMatch(mention -> "AGENT".equals(mention.getType()))) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            enqueueTransactional(event);
            return;
        }
        processCommitted(event);
    }

    private void enqueueTransactional(MessageSentEvent event) {
        Long topicId = event.topicId();
        PendingCommit pending = new PendingCommit(event);
        commitQueues.compute(
            topicId,
            (ignored, current) -> {
                TopicCommitQueue queue = current == null ? new TopicCommitQueue() : current;
                queue.entries.addLast(pending);
                return queue;
            });
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    completeAndDrain(
                        topicId,
                        pending,
                        status == TransactionSynchronization.STATUS_COMMITTED
                            ? CommitState.COMMITTED
                            : CommitState.ROLLED_BACK);
                }
            });
    }

    private void completeAndDrain(Long topicId, PendingCommit pending, CommitState finalState) {
        boolean[] startDrain = new boolean[1];
        commitQueues.computeIfPresent(
            topicId,
            (ignored, queue) -> {
                pending.state = finalState;
                if (!queue.draining) {
                    queue.draining = true;
                    startDrain[0] = true;
                }
                return queue;
            });
        if (!startDrain[0]) {
            return;
        }
        boolean finishedCleanly = false;
        try {
            while (true) {
                MessageSentEvent[] nextEvent = new MessageSentEvent[1];
                commitQueues.computeIfPresent(
                    topicId,
                    (ignored, queue) -> {
                        while (!queue.entries.isEmpty()) {
                            PendingCommit head = queue.entries.peekFirst();
                            if (head.state == CommitState.PENDING) {
                                break;
                            }
                            queue.entries.pollFirst();
                            if (head.state == CommitState.COMMITTED) {
                                nextEvent[0] = head.event;
                                return queue;
                            }
                        }
                        queue.draining = false;
                        return queue.entries.isEmpty() ? null : queue;
                    });
                if (nextEvent[0] == null) {
                    finishedCleanly = true;
                    return;
                }
                processCommitted(nextEvent[0]);
            }
        } finally {
            if (!finishedCleanly) {
                commitQueues.computeIfPresent(
                    topicId,
                    (ignored, queue) -> {
                        queue.draining = false;
                        return queue.entries.isEmpty() ? null : queue;
                    });
            }
        }
    }

    private void processCommitted(MessageSentEvent event) {
        Long messageId = event.messageId();
        List<Mention> mentions = event.mentions();
        if (mentions == null || mentions.isEmpty()) {
            return;
        }
        List<Long> agentIds =
            mentions.stream()
                .filter(mention -> "AGENT".equals(mention.getType()))
                .map(Mention::getId)
                .distinct()
                .toList();
        if (agentIds.isEmpty()) {
            return;
        }
        try {
            MessageEntity message = messageMapper.selectById(messageId);
            if (message == null) {
                return;
            }
            String instruction = messageService.agentInstruction(message);
            MessageSentEvent enriched =
                event.sequenceNo() != null || message.getSequenceNo() == null
                    ? event
                    : new MessageSentEvent(
                        event.actor(),
                        event.projectId(),
                        event.topicId(),
                        event.messageId(),
                        message.getSequenceNo(),
                        event.senderType(),
                        event.senderId(),
                        event.mentions());
            List<Long> groupAgentIds = groupService.groupAgentIds(event.topicId());
            agentIds.stream()
                .filter(groupAgentIds::contains)
                .filter(agentId -> !event.isAgentSender() || !agentId.equals(event.senderId()))
                .forEach(agentId -> dispatch(enriched, agentId, instruction));
        } catch (RuntimeException e) {
            log.warn(
                "message sent post-processing skipped, messageId={}: {}",
                messageId,
                e.getMessage());
        }
    }

    private void dispatch(MessageSentEvent event, Long agentId, String instruction) {
        Runnable worker;
        try {
            worker = agentChatService.admitMention(event, agentId, instruction);
        } catch (RuntimeException e) {
            log.error(
                "agent mention admission failed, topicId={}, agentId={}",
                event.topicId(),
                agentId,
                e);
            return;
        }
        if (worker == null) {
            return;
        }
        try {
            topicAgentExecutor.execute(() -> runOne(event, agentId, worker));
        } catch (RejectedExecutionException exception) {
            log.warn("agent executor rejected dispatch; running on caller thread", exception);
            runOne(event, agentId, worker);
        }
    }

    /**
     * 一个 Agent 的运行失败不能连坐其余被提及的 Agent，每个提及各自兜住异常并保留完整错误日志。
     */
    private void runOne(MessageSentEvent event, Long agentId, Runnable worker) {
        try {
            worker.run();
        } catch (RuntimeException e) {
            log.error(
                "agent run failed, topicId={}, agentId={}",
                event.topicId(),
                agentId,
                e);
        }
    }
}
