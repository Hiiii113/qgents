package qg.qgent.chat.event;

import qg.qgent.chat.dto.Mention;

import java.util.List;

/**
 * 消息提交后通知被提及用户，并启动被 @ 的 Agent。
 */
public record MessageSentEvent(
    Long actor,
    Long projectId,
    Long topicId,
    Long messageId,
    Long sequenceNo,
    String senderType,
    Long senderId,
    List<Mention> mentions) {
    public MessageSentEvent(
        Long actor, Long projectId, Long topicId, Long messageId, List<Mention> mentions) {
        this(actor, projectId, topicId, messageId, null, "USER", actor, mentions);
    }

    public MessageSentEvent(
        Long actor,
        Long projectId,
        Long topicId,
        Long messageId,
        Long sequenceNo,
        List<Mention> mentions) {
        this(actor, projectId, topicId, messageId, sequenceNo, "USER", actor, mentions);
    }

    public boolean isAgentSender() {
        return "AGENT".equals(senderType);
    }
}
