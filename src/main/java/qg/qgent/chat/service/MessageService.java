package qg.qgent.chat.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.entity.DirectConversationEntity;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.dto.KeysetPagination;
import qg.qgent.common.dto.PageInfo;
import qg.qgent.common.dto.PageSlice;
import qg.qgent.common.web.ApiException;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Topic 消息业务：发送、clientMessageId 去重、消息序号分配、历史分页与断线补拉。
 */
@Service
public class MessageService {
    private static final Logger log = LoggerFactory.getLogger(MessageService.class);
    private static final Set<String> PUBLIC_TYPES = Set.of("TEXT", "CODE", "IMAGE", "FILE");

    private final MessageMapper messageMapper;
    private final TopicMapper groupMapper;
    private final DirectConversationMapper directConversations;
    private final UserMapper userMapper;
    private final TopicService groupService;
    private final ObjectMapper mapper;
    private final EventService eventService;
    private final NotificationService notificationService;
    private final MessageViews views;
    private final ApplicationEventPublisher eventPublisher;

    public MessageService(
        MessageMapper messageMapper,
        TopicMapper groupMapper,
        DirectConversationMapper directConversations,
        UserMapper userMapper,
        TopicService groupService,
        ObjectMapper mapper,
        EventService eventService,
        NotificationService notificationService,
        MessageViews views,
        ApplicationEventPublisher eventPublisher) {
        this.messageMapper = messageMapper;
        this.groupMapper = groupMapper;
        this.directConversations = directConversations;
        this.userMapper = userMapper;
        this.groupService = groupService;
        this.mapper = mapper;
        this.eventService = eventService;
        this.notificationService = notificationService;
        this.views = views;
        this.eventPublisher = eventPublisher;
    }

    /**
     * 发送消息（用户路径）。
     * <p>
     * 发送前持有群行锁（FOR UPDATE）以保证 sequence 单调递增；client_message_id 在同一Topic 内唯一，
     * 断线重试或并发撞唯一键时返回原消息（幂等）。
     *
     * @param actor     当前用户 ID
     * @param projectId 项目 ID
     * @param topicId   项目Topic ID
     * @param body      发送请求
     * @return 消息视图
     */
    @Transactional
    public MessageResponse send(Long actor, Long projectId, Long topicId, MessageSendRequest body) {
        // 默认 Topic对项目成员开放，新建群要求受邀成员身份；私聊不是群，不走群接口。
        groupService.requireTopic(projectId, topicId, actor);
        TopicEntity group = lockTopicById(topicId);
        if (group == null || !group.getProjectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        for (Mention mention : mentions(body)) {
            if ("AGENT".equals(mention.getType())) {
                groupService.requireActiveTopicAgent(projectId, topicId, mention.getId());
            }
        }
        return doSend(group, actor, null, actor, body);
    }

    /**
     * 私聊里用户发出的消息；参与者校验由 {@code DirectMessageService} 完成。
     */
    @Transactional
    public MessageResponse sendInConversation(
        Long actor, TopicEntity conversation, MessageSendRequest body) {
        return doSend(lockTopicById(conversation.getId()), actor, null, actor, body);
    }

    /**
     * 私聊里 Agent 的回复：只有这条会话的对端 Agent 能写，其他 Agent 无权进入。
     */
    @Transactional
    public MessageResponse replyInConversation(
        Long agentId, Long conversationId, MessageSendRequest body) {
        TopicEntity conversation = lockTopicById(conversationId);
        if (conversation == null || !conversation.isDirect()) {
            throw new ApiException(
                HttpStatus.NOT_FOUND, "DIRECT_CONVERSATION_NOT_FOUND", "私聊会话不存在或无权访问");
        }
        if (directConversations.countAgentPeer(conversationId, agentId) == 0) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "AGENT_NOT_IN_CONVERSATION",
                "Agent 不是这条私聊的参与者");
        }
        return doSend(conversation, null, agentId, null, body);
    }

    /**
     * 对被 @ 的用户生成站内通知（MESSAGE_MENTION）：发送者、群名与消息文本摘要进通知内容；
     * 排除发送者本人；被提及的 Agent 由消息监听器启动 loop。通知失败不影响消息发送。
     * <p>
     * 由 消息提交后的监听器 在消息事务提交后异步调用，不再占用发送事务与群行锁。
     *
     * @param event       消息发送事件（含 actor/projectId/topicId/messageId/mentions）
     * @param groupName   来源 Topic名（已查好，避免再查一次）
     * @param textPreview 消息文本摘要（由监听器从已落库消息提取；为空则通知不含摘要）
     */
    public void notifyMentionedUsersAfterCommit(
        MessageSentEvent event, String groupName, String textPreview) {
        List<Mention> mentions = event.mentions();
        if (mentions == null || mentions.isEmpty()) {
            return;
        }
        try {
            Long excludedUserId = event.isAgentSender() ? null : event.senderId();
            List<Long> users =
                mentions.stream()
                    .filter(m -> "USER".equals(m.getType()))
                    .filter(m -> m.getId() != null && !m.getId().equals(excludedUserId))
                    .map(Mention::getId)
                    .distinct()
                    .toList();
            if (users.isEmpty()) {
                return;
            }
            String senderName =
                event.isAgentSender()
                    ? views.agentDisplayName(event.senderId())
                    : senderDisplayName(event.senderId() != null ? event.senderId() : event.actor());
            String title = "有人在Topic中提到了你";
            String description =
                senderName
                    + " 在 Topic「"
                    + groupName
                    + "」中提到了你"
                    + (textPreview == null || textPreview.isBlank()
                    ? ""
                    : "：" + textPreview);
            for (Long userId : users) {
                notificationService.notify(
                    userId,
                    event.projectId(),
                    event.topicId(),
                    "MESSAGE_MENTION",
                    title,
                    description,
                    event.messageId() == null ? null : event.messageId().toString());
            }
        } catch (RuntimeException e) {
            log.warn(
                "mention notification skipped, projectId={}, topicId={}, actor={}: {}",
                event.projectId(),
                event.topicId(),
                event.actor(),
                e.getMessage());
        }
    }

    /**
     * 发送者显示名（用户）；查询失败回退「成员」。
     */
    private String senderDisplayName(Long actor) {
        try {
            UserEntity sender = userMapper.selectById(actor);
            return sender == null
                || sender.getDisplayName() == null
                || sender.getDisplayName().isBlank()
                ? "成员"
                : sender.getDisplayName();
        } catch (RuntimeException e) {
            return "成员";
        }
    }

    /**
     * 从消息 content 提取展示文本（TEXT 取 text；其余返回空）。
     */
    private String messageText(Map<String, Object> content) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        Object text = content.get("text");
        if (text instanceof String s && !s.isBlank()) {
            return truncate(s);
        }
        return "";
    }

    /**
     * Agent 接收完整正文，避免把消息协议对象当成任务标题或需求。
     */
    public String agentInstruction(MessageEntity message) {
        Map<String, Object> content =
            readJson(message.getContent(), new TypeReference<Map<String, Object>>() {
            });
        Object text = content.get("text");
        return text instanceof String value ? value : message.getContent();
    }

    /**
     * 提取已落库消息的文本摘要（最长 60 字符），供 消息提交后的监听器 在事务提交后生成 @ 通知内容。
     * <p>
     * 解析失败返回空串而非抛异常：通知失败不阻塞、摘要缺失只影响通知文案。
     *
     * @param message 已落库消息
     * @return 文本摘要（可能为空串）
     */
    public String extractTextPreview(MessageEntity message) {
        if (message == null || message.getContent() == null || message.getContent().isBlank()) {
            return "";
        }
        try {
            Map<String, Object> content =
                readJson(message.getContent(), new TypeReference<Map<String, Object>>() {
                });
            return messageText(content);
        } catch (RuntimeException e) {
            log.warn(
                "message text preview extract failed, messageId={}: {}",
                message.getId(),
                e.getMessage());
            return "";
        }
    }

    private String truncate(String value) {
        return value.length() <= 60 ? value : value.substring(0, 60) + "…";
    }

    /**
     * Agent 回复与用户消息共用序号、引用和幂等规则；发送者为Topic 内的具体 Agent。
     */
    @Transactional
    public MessageResponse sendAsAgent(Long agentId, Long topicId, MessageSendRequest body) {
        return sendAsAgent(agentId, topicId, null, body);
    }

    @Transactional
    public MessageResponse sendAsAgent(
        Long agentId, Long topicId, Long initiatingActorId, MessageSendRequest body) {
        TopicEntity group = lockTopicById(topicId);
        if (group == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        groupService.requireTopicAgent(topicId, agentId);
        for (Mention mention : mentions(body)) {
            if ("AGENT".equals(mention.getType())) {
                groupService.requireActiveTopicAgent(group.getProjectId(), topicId, mention.getId());
            }
        }
        return doSend(group, null, agentId, initiatingActorId, body);
    }

    private TopicEntity lockTopicById(Long topicId) {
        return groupMapper.selectOne(
            Wrappers.<TopicEntity>lambdaQuery()
                .eq(TopicEntity::getId, topicId)
                .last("FOR UPDATE"));
    }

    private MessageResponse doSend(
        TopicEntity group,
        Long authorUserId,
        Long senderAgentId,
        Long initiatingActorId,
        MessageSendRequest body) {
        Long projectId = group.getProjectId();
        Long topicId = group.getId();
        String type = normalizeType(body.getType());
        validateContent(type, body.getContent());
        List<Mention> mentions = mentions(body);
        if (group.isDirect() && !mentions.isEmpty()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "DIRECT_MENTION_NOT_SUPPORTED",
                "私聊不支持提及，直接发消息即可");
        }
        String clientMessageId = trimmed(body.getClientMessageId());

        // clientMessageId 去重：重试命中后返回原消息，不重复写入或触发提及。
        if (clientMessageId != null) {
            MessageEntity existing = findByClientMessageId(topicId, clientMessageId);
            if (existing != null) {
                return views.assemble(List.of(existing), projectId).getFirst();
            }
        }
        if (body.getReplyToId() != null) {
            MessageEntity reply = messageMapper.selectById(body.getReplyToId());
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
        message.setContent(writeJson(body.getContent()));
        message.setMentions(writeJson(mentions));
        message.setReplyToMessageId(body.getReplyToId());
        // 显式使用 UTC：不依赖数据库 DEFAULT CURRENT_TIMESTAMP（其取 MySQL 服务器时区，可能为本地时间）
        message.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        try {
            messageMapper.insert(message);
        } catch (DuplicateKeyException e) {
            // 并发下 clientMessageId 撞唯一键：返回已存在的原消息
            if (clientMessageId != null) {
                MessageEntity existing = findByClientMessageId(topicId, clientMessageId);
                if (existing != null) {
                    return views.assemble(List.of(existing), projectId).getFirst();
                }
            }
            throw new ApiException(HttpStatus.CONFLICT, "MESSAGE_SEND_CONFLICT", "消息发送冲突，请重试");
        }
        groupMapper.update(
            null,
            Wrappers.<TopicEntity>lambdaUpdate()
                .set(TopicEntity::getLastMessageAt, LocalDateTime.now(ZoneOffset.UTC))
                .eq(TopicEntity::getId, topicId));
        // 项目级实时事件：新消息信号（REST 存真相，前端收到后刷新消息列表）
        eventService.publish(
            projectId,
            topicId,
            "message.created",
            id(message.getId()),
            Map.of(
                "projectId",
                id(projectId),
                "topicId",
                id(topicId),
                "messageId",
                id(message.getId()),
                "sequence",
                message.getSequenceNo()));
        // 私聊不产生站内通知或提及，只按对端 Agent 触发一次回复；
        // Topic 消息只处理提及，与消息同事务，回滚时一起回滚。
        if (group.isDirect()) {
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
                    : (initiatingActorId != null ? initiatingActorId : group.getCreatedBy());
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

    private List<Mention> mentions(MessageSendRequest body) {
        return body.getMentions() == null ? List.of() : body.getMentions();
    }

    private String id(Long value) {
        return value == null ? null : value.toString();
    }

    /**
     * 游标拉取Topic 消息，新消息在前；limit 默认 30、最大 100。
     *
     * @param actor     当前用户 ID
     * @param projectId 项目 ID
     * @param topicId   项目Topic ID
     * @param cursor    上一页游标，可为空
     * @param limit     每页数量（自动收敛到 1..100）
     * @return 消息分页结果
     */
    public PageSlice<MessageResponse> list(
        Long actor, Long projectId, Long topicId, String cursor, int limit) {
        // 默认 Topic对项目成员开放，新建群要求受邀成员身份；私聊不是群，不走群接口。
        groupService.requireTopic(projectId, topicId, actor);
        return pageMessages(projectId, topicId, cursor, limit);
    }

    /**
     * 私聊分页；参与者校验由 {@code DirectMessageService} 完成。
     */
    public PageSlice<MessageResponse> listConversation(
        TopicEntity conversation, String cursor, int limit) {
        return pageMessages(conversation.getProjectId(), conversation.getId(), cursor, limit);
    }

    private PageSlice<MessageResponse> pageMessages(
        Long projectId, Long topicId, String cursor, int limit) {
        int pageSize = KeysetPagination.pageSize(limit);
        String scope = "group-messages:" + topicId;
        Long before = KeysetPagination.decodeCursor(cursor, scope);
        List<MessageEntity> rows =
            messageMapper.selectList(
                Wrappers.<MessageEntity>lambdaQuery()
                    .eq(MessageEntity::getTopicId, topicId)
                    .lt(before != null, MessageEntity::getSequenceNo, before)
                    .orderByDesc(MessageEntity::getSequenceNo)
                    .last("limit " + (pageSize + 1)));
        Map<Long, MessageResponse> bySequence =
            views.assemble(rows, projectId).stream()
                .collect(
                    Collectors.toMap(
                        MessageResponse::getSequence, Function.identity()));
        return KeysetPagination.keysetPage(
            rows,
            pageSize,
            scope,
            MessageEntity::getSequenceNo,
            row -> bySequence.get(row.getSequenceNo()));
    }

    /**
     * 拉取指定序号之后的新消息，供实时连接恢复时补齐聊天窗口。
     * 返回结果严格按 sequence 升序；服务端不接受客户端伪造的消息 ID 作为游标。
     */
    public PageSlice<MessageResponse> listAfterSequence(
        Long actor, Long projectId, Long topicId, long afterSequence, int limit) {
        groupService.requireTopic(projectId, topicId, actor);
        return pageMessagesAfterSequence(projectId, topicId, afterSequence, limit);
    }

    /**
     * 私聊增量；参与者校验由 {@code DirectMessageService} 完成。
     */
    public PageSlice<MessageResponse> listConversationAfterSequence(
        TopicEntity conversation, long afterSequence, int limit) {
        return pageMessagesAfterSequence(
            conversation.getProjectId(), conversation.getId(), afterSequence, limit);
    }

    private PageSlice<MessageResponse> pageMessagesAfterSequence(
        Long projectId, Long topicId, long afterSequence, int limit) {
        if (afterSequence < 0) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST, "INVALID_MESSAGE_CURSOR", "afterSequence 必须为非负数");
        }
        int pageSize = KeysetPagination.pageSize(limit);
        List<MessageEntity> rows =
            messageMapper.selectAfterSequence(topicId, afterSequence, pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        List<MessageResponse> page =
            views.assemble(rows.stream().limit(pageSize).toList(), projectId);
        // 增量补拉的续读参数是消息序号，不使用游标
        String nextCursor = hasMore ? String.valueOf(page.getLast().getSequence()) : null;
        return new PageSlice<>(page, new PageInfo(nextCursor, hasMore));
    }

    /**
     * 按消息 ID 拉取单条Topic 消息，供通知跳转和回复定位使用。
     * <p>
     * 场景：通知点击跳转后，目标消息较旧不在前端已加载的分页窗口内时，前端调用本接口拉取
     * 该条消息合并进本地列表再滚动高亮。权限与Topic 成员可见性校验同列表接口。
     *
     * @param actor     当前用户 ID
     * @param projectId 项目 ID
     * @param topicId   项目Topic ID
     * @param messageId 目标消息 ID
     * @return 消息视图（含发送者名称）
     */
    public MessageResponse getMessage(Long actor, Long projectId, Long topicId, Long messageId) {
        // 默认 Topic对项目成员开放，新建群要求受邀成员身份；私聊不是群，不走群接口。
        groupService.requireTopic(projectId, topicId, actor);
        return readMessage(projectId, topicId, messageId);
    }

    /**
     * 私聊单条消息；参与者校验由 {@code DirectMessageService} 完成。
     */
    public MessageResponse getConversationMessage(TopicEntity conversation, Long messageId) {
        return readMessage(conversation.getProjectId(), conversation.getId(), messageId);
    }

    /**
     * 会话参与者可读的单条消息：Topic与私聊共用的成员校验，管理员没有越过参与者的入口。
     */
    public MessageResponse getParticipantMessage(
        Long actor, Long projectId, Long conversationId, Long messageId) {
        groupService.requireTopicMember(projectId, conversationId, actor);
        return readMessage(projectId, conversationId, messageId);
    }

    private MessageResponse readMessage(Long projectId, Long topicId, Long messageId) {
        MessageEntity message = messageMapper.selectById(messageId);
        if (message == null || !topicId.equals(message.getTopicId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "消息不存在或不属于该 Topic");
        }
        return views.assemble(List.of(message), projectId).getFirst();
    }

    private MessageEntity findByClientMessageId(Long topicId, String clientMessageId) {
        return messageMapper.selectOne(
            Wrappers.<MessageEntity>lambdaQuery()
                .eq(MessageEntity::getTopicId, topicId)
                .eq(MessageEntity::getClientMessageId, clientMessageId));
    }

    private String normalizeType(String type) {
        if (type == null) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_TYPE_INVALID", "不支持的消息类型");
        }
        String normalized = type.trim().toUpperCase(Locale.ROOT);
        if (!PUBLIC_TYPES.contains(normalized)) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_TYPE_INVALID", "不支持的消息类型");
        }
        return normalized;
    }

    private void validateContent(String type, Map<String, Object> content) {
        if (content == null || content.isEmpty()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_CONTENT_INVALID", "消息内容不能为空");
        }
        switch (type) {
            case "TEXT" -> {
                requireField(content, "text", "文本消息缺少 text 字段");
            }
            case "CODE" -> {
                requireField(content, "language", "代码消息缺少 language 字段");
                requireField(content, "code", "代码消息缺少 code 字段");
            }
            case "IMAGE", "FILE" -> requireField(content, "attachmentId", type + " 消息缺少 attachmentId 字段");
            default -> throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_TYPE_INVALID", "不支持的消息类型");
        }
    }

    private void requireField(Map<String, Object> content, String field, String message) {
        Object value = content.get(field);
        if (!(value instanceof String s) || s.isBlank()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_CONTENT_INVALID", message);
        }
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("消息内容序列化失败", e);
        }
    }

    private <T> T readJson(String json, TypeReference<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("消息内容解析失败", e);
        }
    }

    private String trimmed(String value) {
        return value == null ? null : value.trim();
    }
}
