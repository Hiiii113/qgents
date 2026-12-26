package qg.qgent.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.common.dto.PageSlice;
import qg.qgent.common.web.ApiException;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.user.mapper.UserMapper;

import java.util.List;

/**
 * Topic 和私聊消息入口，负责会话权限和发送事务。
 */
@Service
public class MessageService {
    private final TopicMapper topicMapper;
    private final DirectConversationMapper directConversations;
    private final TopicService topicService;
    private final MessageContent content;
    private final MessageWriter writer;
    private final MessageQueries queries;
    private final MessageMentionNotifications mentionNotifications;

    public MessageService(
        MessageMapper messageMapper,
        TopicMapper topicMapper,
        DirectConversationMapper directConversations,
        UserMapper userMapper,
        TopicService topicService,
        ObjectMapper mapper,
        EventService eventService,
        NotificationService notificationService,
        MessageViews views,
        ApplicationEventPublisher eventPublisher) {
        this.topicMapper = topicMapper;
        this.directConversations = directConversations;
        this.topicService = topicService;
        this.content = new MessageContent(mapper);
        this.writer = new MessageWriter(
            messageMapper, topicMapper, directConversations, eventService, views, eventPublisher, content);
        this.queries = new MessageQueries(messageMapper, views);
        this.mentionNotifications = new MessageMentionNotifications(userMapper, notificationService, views);
    }

    /**
     * 发送消息（用户路径）。
     * <p>
     * 发送前持有会话行锁（FOR UPDATE）以保证 sequence 单调递增；client_message_id 在同一Topic 内唯一，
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
        // 默认 Topic对项目成员开放，受限 Topic要求受邀成员身份；私聊使用独立入口。
        topicService.requireTopic(projectId, topicId, actor);
        TopicEntity topic = topicMapper.selectByIdForUpdate(topicId);
        if (topic == null || !topic.getProjectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        requireActiveMentionedAgents(projectId, topicId, body.mentions());
        return writer.write(topic, actor, null, actor, body);
    }

    /**
     * 私聊里用户发出的消息；参与者校验由 {@code DirectMessageService} 完成。
     */
    @Transactional
    public MessageResponse sendInConversation(
        Long actor, TopicEntity conversation, MessageSendRequest body) {
        TopicEntity lockedConversation = topicMapper.selectByIdForUpdate(conversation.getId());
        return writer.write(lockedConversation, actor, null, actor, body);
    }

    /**
     * 私聊里 Agent 的回复：只有这条会话的对端 Agent 能写，其他 Agent 无权进入。
     */
    @Transactional
    public MessageResponse replyInConversation(
        Long agentId, Long conversationId, MessageSendRequest body) {
        TopicEntity conversation = topicMapper.selectByIdForUpdate(conversationId);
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
        return writer.write(conversation, null, agentId, null, body);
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
        TopicEntity topic = topicMapper.selectByIdForUpdate(topicId);
        if (topic == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        topicService.requireTopicAgent(topicId, agentId);
        requireActiveMentionedAgents(topic.getProjectId(), topicId, body.mentions());
        return writer.write(topic, null, agentId, initiatingActorId, body);
    }

    private void requireActiveMentionedAgents(Long projectId, Long topicId, List<Mention> mentions) {
        if (mentions == null) {
            return;
        }
        for (Mention mention : mentions) {
            if ("AGENT".equals(mention.type())) {
                topicService.requireActiveTopicAgent(projectId, topicId, mention.id());
            }
        }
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
        // 默认 Topic对项目成员开放，受限 Topic要求受邀成员身份；私聊使用独立入口。
        topicService.requireTopic(projectId, topicId, actor);
        return queries.page(projectId, topicId, cursor, limit);
    }

    /**
     * 私聊分页；参与者校验由 {@code DirectMessageService} 完成。
     */
    public PageSlice<MessageResponse> listConversation(
        TopicEntity conversation, String cursor, int limit) {
        return queries.page(conversation.getProjectId(), conversation.getId(), cursor, limit);
    }

    /**
     * 拉取指定序号之后的新消息，供实时连接恢复时补齐聊天窗口。
     * 返回结果严格按 sequence 升序；服务端不接受客户端伪造的消息 ID 作为游标。
     */
    public PageSlice<MessageResponse> listAfterSequence(
        Long actor, Long projectId, Long topicId, long afterSequence, int limit) {
        topicService.requireTopic(projectId, topicId, actor);
        return queries.pageAfterSequence(projectId, topicId, afterSequence, limit);
    }

    /**
     * 私聊增量；参与者校验由 {@code DirectMessageService} 完成。
     */
    public PageSlice<MessageResponse> listConversationAfterSequence(
        TopicEntity conversation, long afterSequence, int limit) {
        return queries.pageAfterSequence(
            conversation.getProjectId(), conversation.getId(), afterSequence, limit);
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
        // 默认 Topic对项目成员开放，受限 Topic要求受邀成员身份；私聊使用独立入口。
        topicService.requireTopic(projectId, topicId, actor);
        return queries.get(projectId, topicId, messageId);
    }

    /**
     * 私聊单条消息；参与者校验由 {@code DirectMessageService} 完成。
     */
    public MessageResponse getConversationMessage(TopicEntity conversation, Long messageId) {
        return queries.get(conversation.getProjectId(), conversation.getId(), messageId);
    }

    /**
     * 会话参与者可读的单条消息：Topic与私聊共用的成员校验，管理员没有越过参与者的入口。
     */
    public MessageResponse getParticipantMessage(
        Long actor, Long projectId, Long conversationId, Long messageId) {
        topicService.requireTopicMember(projectId, conversationId, actor);
        return queries.get(projectId, conversationId, messageId);
    }

    /**
     * Agent 接收完整正文，避免把消息协议对象当成任务标题或需求。
     */
    public String agentInstruction(MessageEntity message) {
        return content.agentInstruction(message);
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
        return content.extractTextPreview(message);
    }

    /**
     * 对被 @ 的用户生成站内通知（MESSAGE_MENTION）：发送者、Topic 名与消息文本摘要进通知内容；
     * 排除发送者本人；被提及的 Agent 由消息监听器启动 loop。通知失败不影响消息发送。
     * <p>
     * 由 消息提交后的监听器 在消息事务提交后异步调用，不再占用发送事务与会话行锁。
     *
     * @param event       消息发送事件（含 actor/projectId/topicId/messageId/mentions）
     * @param topicName   来源 Topic名（已查好，避免再查一次）
     * @param textPreview 消息文本摘要（由监听器从已落库消息提取；为空则通知不含摘要）
     */
    public void notifyMentionedUsersAfterCommit(
        MessageSentEvent event, String topicName, String textPreview) {
        mentionNotifications.notifyUsers(event, topicName, textPreview);
    }
}
