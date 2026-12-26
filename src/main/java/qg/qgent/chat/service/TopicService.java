package qg.qgent.chat.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.*;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.*;
import qg.qgent.chat.mapper.view.TopicMemberCountRow;
import qg.qgent.chat.mapper.view.TopicUnreadRow;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.event.ProjectCreatedEvent;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class TopicService {
    private static final String DEFAULT_TOPIC_TITLE = "项目Topic";

    private final TopicMapper topicMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final TopicUserMapper topicUserMapper;
    private final MessageMapper messageMapper;
    private final ConversationState conversationState;
    private final UserTopicPreferenceMapper userTopicPreferenceMapper;
    private final ProjectAccessService access;
    private final EventService eventService;
    private final TopicAgentMapper topicAgentMapper;
    private final AgentService agents;

    public TopicService(
        TopicMapper topicMapper,
        ProjectMemberMapper projectMemberMapper,
        TopicUserMapper topicUserMapper,
        MessageMapper messageMapper,
        ConversationState conversationState,
        UserTopicPreferenceMapper userTopicPreferenceMapper,
        ProjectAccessService access,
        EventService eventService,
        TopicAgentMapper topicAgentMapper,
        AgentService agents) {
        this.topicMapper = topicMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.topicUserMapper = topicUserMapper;
        this.messageMapper = messageMapper;
        this.conversationState = conversationState;
        this.userTopicPreferenceMapper = userTopicPreferenceMapper;
        this.access = access;
        this.eventService = eventService;
        this.topicAgentMapper = topicAgentMapper;
        this.agents = agents;
    }

    @EventListener
    @Transactional
    public void onProjectCreated(ProjectCreatedEvent event) {
        ensureProjectTopic(event.projectId(), event.creatorUserId(), event.projectName());
    }

    @Transactional
    public TopicResponse ensureProjectTopic(Long projectId, Long createdBy, String projectName) {
        TopicEntity existing =
            topicMapper.selectOne(
                Wrappers.<TopicEntity>lambdaQuery()
                    .eq(TopicEntity::getProjectId, projectId)
                    .eq(TopicEntity::getDefaultTopic, true));
        if (existing != null) {
            return toResponse(existing);
        }
        String title =
            projectName == null || projectName.isBlank()
                ? DEFAULT_TOPIC_TITLE
                : projectName.trim();
        TopicEntity topic = new TopicEntity();
        topic.setProjectId(projectId);
        topic.setCreatedBy(createdBy);
        topic.setName(title);
        topic.setDefaultTopic(true);
        topic.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        topicMapper.insert(topic);
        topicAgentMapper.insertAgent(topic.getId(), agents.defaultAgent(projectId).getId());
        eventService.publish(
            projectId,
            topic.getId(),
            "topic.created",
            id(topic.getId()),
            Map.of("projectId", id(projectId), "topicId", id(topic.getId())));
        return toResponse(topic);
    }

    public List<TopicResponse> list(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        return topicResponses(topicMapper.listVisibleByProject(projectId, actor), actor);
    }

    /**
     * 列表与详情共用消息摘要、未读数和个人置顶状态的组装逻辑。
     */
    private List<TopicResponse> topicResponses(List<TopicEntity> topics, Long actor) {
        if (topics.isEmpty()) {
            return List.of();
        }
        List<Long> visibleTopicIds = topics.stream().map(TopicEntity::getId).toList();
        Map<Long, TopicLatestMessage> latestByTopic = conversationState.latestMessages(visibleTopicIds);
        Map<Long, Long> unreadByTopic = conversationState.unreadCounts(visibleTopicIds, actor);
        Map<Long, Long> mentionUnreadByTopic = countMentionUnread(visibleTopicIds, actor);
        Set<Long> pinnedTopics = Set.copyOf(userTopicPreferenceMapper.selectPinnedTopicIds(actor, visibleTopicIds));
        Map<Long, Long> membersByTopic = memberCounts(visibleTopicIds);
        return topics.stream()
            .map(topic -> toResponse(topic,
                latestByTopic.get(topic.getId()),
                membersByTopic.getOrDefault(topic.getId(), 0L),
                unreadByTopic.getOrDefault(topic.getId(), 0L),
                mentionUnreadByTopic.getOrDefault(topic.getId(), 0L),
                pinnedTopics.contains(topic.getId())))
            .toList();
    }

    private Map<Long, Long> memberCounts(List<Long> topicIds) {
        return topicMapper.countMembersByTopicIds(topicIds).stream()
            .collect(Collectors.toMap(TopicMemberCountRow::getTopicId, TopicMemberCountRow::getMemberCount));
    }

    private Map<Long, Long> countMentionUnread(List<Long> topicIds, Long actor) {
        // mentions 里的 id 以十进制字符串存储，JSON 匹配需要同形字符串参数。
        return messageMapper
            .countMentionUnreadByTopicIds(topicIds, actor, actor.toString())
            .stream()
            .collect(Collectors.toMap(TopicUnreadRow::getTopicId, TopicUnreadRow::getUnread));
    }

    public TopicResponse get(Long actor, Long projectId, Long topicId) {
        TopicEntity topic = requireTopic(projectId, topicId, actor);
        return topicResponses(List.of(topic), actor).getFirst();
    }

    @Transactional
    public TopicResponse update(Long actor, Long projectId, Long topicId, TopicUpdateRequest body) {
        TopicEntity topic = requireTopic(projectId, topicId, actor);
        if (!topic.getCreatedBy().equals(actor)) {
            access.requireProjectAdmin(projectId, actor);
        }
        if (body.getTitle() != null && body.getTitle().isBlank()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "TOPIC_TITLE_REQUIRED", "Topic 名称不能为空");
        }
        if (body.getTitle() == null) {
            return get(actor, projectId, topicId);
        }
        topicMapper.update(
            null,
            Wrappers.<TopicEntity>lambdaUpdate()
                .set(TopicEntity::getName, body.getTitle().trim())
                .eq(TopicEntity::getId, topicId));
        eventService.publish(
            projectId,
            topicId,
            "topic.updated",
            id(topicId),
            Map.of("projectId", id(projectId), "topicId", id(topicId)));
        return get(actor, projectId, topicId);
    }

    public List<TopicMemberResponse> members(Long actor, Long projectId, Long topicId) {
        TopicEntity topic = requireTopic(projectId, topicId, actor);
        List<TopicMemberResponse> members = new ArrayList<>();
        boolean defaultTopic = isDefault(topic);
        var userMembers =
            defaultTopic
                ? projectMemberMapper.selectMembers(projectId)
                : topicUserMapper.selectMembers(topicId);
        userMembers.stream()
            .map(m ->
                new TopicMemberResponse(
                    m.getUserId().toString(),
                    m.getDisplayName(),
                    m.getAvatarUrl(),
                    null,
                    "USER"))
            .forEach(members::add);
        topicAgentMapper.selectAgents(topicId).stream()
            .map(agent ->
                new TopicMemberResponse(
                    agent.getAgentId().toString(),
                    agent.getName(),
                    agent.getAvatarUrl(),
                    null,
                    "AGENT",
                    agent.getDescription()))
            .forEach(members::add);
        return members;
    }

    /**
     * 会话参与者校验：Topic和私聊共用同一条 topics 行与 topic_users 成员关系。
     * 项目管理员没有越过参与者的入口。
     */
    public TopicEntity requireTopicMember(Long projectId, Long topicId, Long actor) {
        access.requireProjectMember(projectId, actor);
        TopicEntity topic = requireTopicInProject(projectId, topicId);
        if (!isDefault(topic) && !topicUserMapper.selectUserIds(topicId).contains(actor)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        return topic;
    }

    /**
     * Topic 专属能力（成员、资料、Topic 记忆）的入口：私聊会话在这里按不存在处理。
     */
    public TopicEntity requireTopic(Long projectId, Long topicId, Long actor) {
        TopicEntity topic = requireTopicMember(projectId, topicId, actor);
        if (topic.isDirect()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        return topic;
    }

    /**
     * 发送消息与 Agent 回复前校验：传入的 Agent 必须是本Topic 成员。
     */
    public void requireTopicAgent(Long topicId, Long agentId) {
        if (agentId == null || !topicAgentMapper.selectAgentIds(topicId).contains(agentId)) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_NOT_IN_TOPIC", "Agent 未加入当前Topic");
        }
    }

    /**
     * 用户提及 Agent 前校验：必须是本Topic 成员，且仍处于启用状态；已停用的 Agent 不能被发起新的对话。
     */
    public void requireActiveTopicAgent(Long projectId, Long topicId, Long agentId) {
        requireTopicAgent(topicId, agentId);
        agents.requireActiveProjectAgent(projectId, agentId);
    }

    /**
     * Topic 内 Agent 成员 ID；只有它们在Topic 内被 @ 时才启动运行。
     */
    public List<Long> topicAgentIds(Long topicId) {
        return topicAgentMapper.selectAgentIds(topicId);
    }

    /**
     * 会话的实时推送目标：默认 Topic是全部项目成员，Topic与私聊是 topic_users 成员。
     * 只做推送寻址，不校验调用者权限。
     */
    public Set<Long> memberUserIds(Long topicId) {
        TopicEntity topic = topicMapper.selectById(topicId);
        if (topic == null) {
            return Set.of();
        }
        if (isDefault(topic)) {
            return projectMemberMapper.selectMembers(topic.getProjectId()).stream()
                .map(member -> member.getUserId())
                .collect(Collectors.toSet());
        }
        return Set.copyOf(topicUserMapper.selectUserIds(topicId));
    }

    private String id(Long value) {
        return value == null ? null : value.toString();
    }

    @Transactional
    public TopicReadResponse markRead(Long actor, Long projectId, Long topicId) {
        requireTopic(projectId, topicId, actor);
        long latest = conversationState.advanceRead(actor, topicId);
        return new TopicReadResponse(id(topicId), latest, 0L);
    }

    @Transactional
    public TopicPinResponse setPinned(Long actor, Long projectId, Long topicId, boolean pinned) {
        requireTopic(projectId, topicId, actor);
        userTopicPreferenceMapper.upsertPin(actor, topicId, pinned);
        return new TopicPinResponse(id(topicId), pinned);
    }

    private TopicEntity requireTopicInProject(Long projectId, Long topicId) {
        TopicEntity topic = topicMapper.selectById(topicId);
        if (topic == null || !topic.getProjectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        return topic;
    }

    private TopicResponse toResponse(TopicEntity topic) {
        long members = memberCounts(List.of(topic.getId())).getOrDefault(topic.getId(), 0L);
        return toResponse(topic, null, members, 0L, 0L, false);
    }

    private TopicResponse toResponse(
        TopicEntity topic, TopicLatestMessage latestMessage, long members, long unreadCount,
        long mentionedUnread, boolean pinned) {
        return new TopicResponse(
            topic.getId().toString(),
            topic.getProjectId().toString(),
            topic.getName(),
            id(topic.getCreatedBy()),
            iso(topic.getLastMessageAt()),
            iso(ConversationState.activity(topic)),
            latestMessage,
            iso(topic.getCreatedAt()),
            members,
            unreadCount,
            mentionedUnread,
            pinned,
            isDefault(topic));
    }

    private boolean isDefault(TopicEntity topic) {
        return Boolean.TRUE.equals(topic.getDefaultTopic());
    }

    /**
     * 项目成员可以创建 Topic，创建者自动加入，邀请范围限于项目成员和项目内的 Agent。
     */
    @Transactional
    public TopicResponse create(Long actor, Long projectId, TopicCreateRequest body) {
        access.requireProjectMember(projectId, actor);
        TopicEntity topic = new TopicEntity();
        topic.setProjectId(projectId);
        topic.setCreatedBy(actor);
        topic.setDefaultTopic(false);
        topic.setName(body.getTitle().trim());
        topic.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        validateInvites(projectId, body.getUserIds(), body.getAgentIds());
        topicMapper.insert(topic);
        topicUserMapper.insertUser(topic.getId(), actor);
        addMembers(topic.getId(), body.getUserIds());
        body.getAgentIds().forEach(agentId -> topicAgentMapper.insertAgent(topic.getId(), agentId));
        eventService.publish(
            projectId,
            topic.getId(),
            "topic.created",
            id(topic.getId()),
            Map.of("projectId", id(projectId), "topicId", id(topic.getId())));
        return toResponse(topic);
    }

    @Transactional
    public List<TopicMemberResponse> invite(
        Long actor, Long projectId, Long topicId, TopicInviteRequest body) {
        TopicEntity topic = requireTopic(projectId, topicId, actor);
        validateInvites(projectId, body.getUserIds(), body.getAgentIds());
        // 默认 Topic的用户随项目同步，只需追加 Agent。
        addMembers(topicId, isDefault(topic) ? List.of() : body.getUserIds());
        body.getAgentIds().forEach(agentId -> topicAgentMapper.insertAgent(topicId, agentId));
        eventService.publish(
            projectId,
            topicId,
            "topic.member.updated",
            id(topicId),
            Map.of("projectId", id(projectId), "topicId", id(topicId)));
        return members(actor, projectId, topicId);
    }

    private void validateInvites(Long projectId, List<Long> users, List<Long> agentIds) {
        if (users == null
            || agentIds == null
            || users.stream().anyMatch(java.util.Objects::isNull)
            || agentIds.stream().anyMatch(java.util.Objects::isNull)) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_TOPIC_MEMBER", "请选择有效成员");
        }
        for (Long userId : users) access.requireProjectMember(projectId, userId);
        agents.requireProjectAgents(projectId, agentIds);
    }

    private void addMembers(Long topicId, List<Long> users) {
        users.stream().distinct().forEach(userId -> topicUserMapper.insertUser(topicId, userId));
    }

    private String iso(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }
}
