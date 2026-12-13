package qg.qgent.harness.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.runtime.AgentChatService;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 将已提交的 Agent 提及适配为 Harness 运行；普通聊天和用户提及不调用模型。
 */
@Component
public class MessageSentListener {
    private static final Logger log = LoggerFactory.getLogger(MessageSentListener.class);

    private final MessageMapper messageMapper;
    private final AgentChatService agentChatService;
    private final MessageService messageService;
    private final TopicService groupService;
    private final Executor topicAgentExecutor;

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
     * 消息提交后分发，每个 Agent 的运行独立执行。
     * <p>
     * 每个被 @ 且在当前Topic 内的 Agent 各自启动一轮运行；重复提及同一 Agent 只启动一次。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMessageSent(MessageSentEvent event) {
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
