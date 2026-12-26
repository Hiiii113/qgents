package qg.qgent.chat.service;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.DirectConversationEntity;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.common.web.ApiException;
import qg.qgent.realtime.service.EventService;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 写入消息并发布事件，由调用方持有会话行锁和事务。
 */
final class MessageWriter {
    private final MessageMapper messageMapper;
    private final TopicMapper topicMapper;
    private final DirectConversationMapper directConversations;
    private final EventService eventService;
    private final MessageViews views;
    private final ApplicationEventPublisher eventPublisher;
    private final MessageContent content;
    private final TopicService topicService;

    MessageWriter(
        MessageMapper messageMapper,
        TopicMapper topicMapper,
        DirectConversationMapper directConversations,
        EventService eventService,
        MessageViews views,
        ApplicationEventPublisher eventPublisher,
        MessageContent content,
        TopicService topicService) {
        this.messageMapper = messageMapper;
        this.topicMapper = topicMapper;
        this.directConversations = directConversations;
        this.eventService = eventService;
        this.views = views;
        this.eventPublisher = eventPublisher;
        this.content = content;
        this.topicService = topicService;
    }

    MessageResponse write(
        TopicEntity topic,
        Long authorUserId,
        Long senderAgentId,
        Long initiatingActorId,
        MessageSendRequest body) {
        Long projectId = topic.getProjectId();
        Long topicId = topic.getId();
        String type = content.normalizeAndValidate(body.type(), body.content());
        List<Mention> mentions = body.mentions() == null ? List.of() : body.mentions();
        if (topic.isDirect() && !mentions.isEmpty()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "DIRECT_MENTION_NOT_SUPPORTED",
                "私聊不支持提及，直接发消息即可");
        }
        String clientMessageId = body.clientMessageId();
        if (clientMessageId != null) {
            clientMessageId = clientMessageId.trim();
        }

        // clientMessageId 去重：重试命中后返回原消息，不重复写入或触发提及。
        if (clientMessageId != null) {
            MessageEntity existing = messageMapper.selectByClientMessageId(topicId, clientMessageId);
            if (existing != null) {
                return views.assemble(List.of(existing), projectId).getFirst();
            }
        }
        validateMentions(projectId, topicId, mentions);
        if (body.replyToId() != null) {
            MessageEntity reply = messageMapper.selectById(body.replyToId());
            if (reply == null || !reply.getTopicId().equals(topicId)) {
                throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "REPLY_MESSAGE_NOT_FOUND", "被回复的消息不存在");
            }
        }

        MessageEntity message = new MessageEntity();
        message.setTopicId(topicId);
        message.setSequenceNo(messageMapper.nextSequence(topicId));
        message.setAuthorUserId(authorUserId);
        message.setSenderType(authorUserId == null ? "AGENT" : "USER");
        message.setSenderAgentId(senderAgentId);
        message.setClientMessageId(clientMessageId);
        message.setMessageType(type);
        message.setContent(content.writeJson(body.content()));
        message.setMentions(content.writeJson(mentions));
        message.setReplyToMessageId(body.replyToId());
        // 显式使用 UTC：不依赖数据库 DEFAULT CURRENT_TIMESTAMP（其取 MySQL 服务器时区，可能为本地时间）
        message.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        try {
            messageMapper.insert(message);
        } catch (DuplicateKeyException e) {
            // 并发下 clientMessageId 撞唯一键：返回已存在的原消息
            if (clientMessageId != null) {
                MessageEntity existing = messageMapper.selectByClientMessageId(topicId, clientMessageId);
                if (existing != null) {
                    return views.assemble(List.of(existing), projectId).getFirst();
                }
            }
            throw new ApiException(HttpStatus.CONFLICT, "MESSAGE_SEND_CONFLICT", "消息发送冲突，请重试");
        }
        topicMapper.updateLastMessageAt(topicId, LocalDateTime.now(ZoneOffset.UTC));
        publishMessageCreated(projectId, topicId, message);
        // 私聊不产生站内通知或提及，只按对端 Agent 触发一次回复；
        // Topic 消息只处理提及，与消息同事务，回滚时一起回滚。
        if (topic.isDirect()) {
            Long agentId = authorUserId == null ? null : directAgentPeer(topicId);
            if (agentId != null) {
                eventPublisher.publishEvent(
                    new DirectMessageSentEvent(
                        authorUserId,
                        projectId,
                        topicId,
                        message.getId(),
                        agentId,
                        message.getSequenceNo()));
            }
        } else if (!mentions.isEmpty() && (authorUserId != null || senderAgentId != null)) {
            // 新建人类消息或 Agent 消息携带有效提及时统一发布事件；幂等返回不重复通知或启动 Agent。
            Long effectiveActor =
                authorUserId != null
                    ? authorUserId
                    : (initiatingActorId != null ? initiatingActorId : topic.getCreatedBy());
            String senderType = authorUserId != null ? "USER" : "AGENT";
            Long senderId = authorUserId != null ? authorUserId : senderAgentId;
            eventPublisher.publishEvent(
                new MessageSentEvent(
                    effectiveActor,
                    projectId,
                    topicId,
                    message.getId(),
                    message.getSequenceNo(),
                    senderType,
                    senderId,
                    mentions));
        }
        return views.assemble(List.of(message), projectId).getFirst();
    }

    private void validateMentions(Long projectId, Long topicId, List<Mention> mentions) {
        Set<Long> visibleUsers = mentions.stream().anyMatch(m -> "USER".equals(m.type()))
            ? topicService.memberUserIds(topicId)
            : Set.of();
        for (Mention mention : mentions) {
            if ("AGENT".equals(mention.type())) {
                topicService.requireActiveTopicAgent(projectId, topicId, mention.id());
            } else if ("USER".equals(mention.type()) && !visibleUsers.contains(mention.id())) {
                throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "USER_NOT_IN_TOPIC", "用户未加入当前 Topic");
            }
        }
    }

    private void publishMessageCreated(Long projectId, Long topicId, MessageEntity message) {
        // 项目级实时事件：新消息信号（REST 存真相，前端收到后刷新消息列表）
        String messageId = id(message.getId());
        eventService.publish(
            projectId,
            topicId,
            "message.created",
            messageId,
            Map.of(
                "projectId", id(projectId),
                "topicId", id(topicId),
                "messageId", messageId,
                "sequence", message.getSequenceNo()));
    }

    /**
     * 私聊对端 Agent；会话行存在但参与者缺失说明数据已损坏，直接暴露。
     */
    private Long directAgentPeer(Long conversationId) {
        DirectConversationEntity conversation = directConversations.selectById(conversationId);
        if (conversation == null) {
            throw new IllegalStateException("私聊会话缺少参与者, conversationId=" + conversationId);
        }
        return conversation.agentPeerId();
    }

    private String id(Long value) {
        return value == null ? null : value.toString();
    }
}
