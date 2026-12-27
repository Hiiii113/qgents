package qg.qgent.harness.integration;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.runtime.AgentChatService;

/**
 * 私聊消息提交后同步完成准入与合并，再异步运行对端 Agent 的回复；幂等重试返回原消息时不会发出本事件。
 */
@Component
public class DirectMessageSentListener {
    private static final Logger log = LoggerFactory.getLogger(DirectMessageSentListener.class);

    private final MessageMapper messages;
    private final AgentChatService agentChatService;
    private final MessageService messageService;
    private final Executor agentExecutor;

    public DirectMessageSentListener(
        MessageMapper messages,
        AgentChatService agentChatService,
        MessageService messageService,
        @Qualifier("agentExecutor") Executor agentExecutor) {
        this.messages = messages;
        this.agentChatService = agentChatService;
        this.messageService = messageService;
        this.agentExecutor = agentExecutor;
    }

    /**
     * 在提交后同步占槽或追加进运行中队列，仅首个占槽任务交由 agentExecutor 异步执行。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDirectMessageSent(DirectMessageSentEvent event) {
        try {
            MessageEntity message = messages.selectById(event.messageId());
            if (message == null) {
                return;
            }
            DirectMessageSentEvent enriched =
                event.sequenceNo() != null || message.getSequenceNo() == null
                    ? event
                    : new DirectMessageSentEvent(
                        event.actor(),
                        event.projectId(),
                        event.conversationId(),
                        event.messageId(),
                        event.agentId(),
                        message.getSequenceNo());
            Runnable worker =
                agentChatService.admitDirectMessage(
                    enriched, messageService.agentInstruction(message));
            if (worker == null) {
                return;
            }
            try {
                agentExecutor.execute(() -> runDirect(enriched, worker));
            } catch (RejectedExecutionException exception) {
                log.warn(
                    "agent executor rejected direct message dispatch; running on caller thread",
                    exception);
                runDirect(enriched, worker);
            }
        } catch (RuntimeException e) {
            log.warn(
                "direct message agent run skipped, conversationId={}, agentId={}: {}",
                event.conversationId(),
                event.agentId(),
                e.getMessage());
        }
    }

    private void runDirect(DirectMessageSentEvent event, Runnable worker) {
        try {
            worker.run();
        } catch (RuntimeException e) {
            log.warn(
                "direct message agent run failed, conversationId={}, agentId={}: {}",
                event.conversationId(),
                event.agentId(),
                e.getMessage());
        }
    }
}
