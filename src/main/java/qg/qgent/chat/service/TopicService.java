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
import qg.qgent.chat.mapper.view.TopicLatestMessageRow;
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
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class TopicService {
    private static final String DEFAULT_TOPIC_TITLE = "项目Topic";

    private final TopicMapper groupMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final TopicUserMapper groupUserMapper;
    private final MessageMapper messageMapper;
    private final TopicReadStateMapper groupReadStateMapper;
    private final UserTopicPreferenceMapper userTopicPreferenceMapper;
    private final ProjectAccessService access;
    private final EventService eventService;
    private final TopicAgentMapper groupAgentMapper;
    private final AgentService agents;

    public TopicService(
        TopicMapper groupMapper,
        ProjectMemberMapper projectMemberMapper,
        TopicUserMapper groupUserMapper,
        MessageMapper messageMapper,
        TopicReadStateMapper groupReadStateMapper,
        UserTopicPreferenceMapper userTopicPreferenceMapper,
        ProjectAccessService access,
        EventService eventService,
        TopicAgentMapper groupAgentMapper,
        AgentService agents) {
        this.groupMapper = groupMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.groupUserMapper = groupUserMapper;
        this.messageMapper = messageMapper;
        this.groupReadStateMapper = groupReadStateMapper;
        this.userTopicPreferenceMapper = userTopicPreferenceMapper;
        this.access = access;
        this.eventService = eventService;
        this.groupAgentMapper = groupAgentMapper;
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
            groupMapper.selectOne(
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
        TopicEntity group = new TopicEntity();
        group.setProjectId(projectId);
        group.setCreatedBy(createdBy);
        group.setName(title);
        group.setDefaultTopic(true);
        group.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        groupMapper.insert(group);
        groupAgentMapper.insertAgent(group.getId(), agents.defaultAgent(projectId).getId());
        eventService.publish(
            projectId,
            group.getId(),
            "topic.created",
            id(group.getId()),
            Map.of("projectId", id(projectId), "topicId", id(group.getId())));
        return toResponse(group);
    }

    public List<TopicResponse> list(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        return groupResponses(groupMapper.listByProject(projectId), actor);
    }

    /**
     * 列表与详情共用消息摘要、未读数和个人置顶状态的组装逻辑。
     */
    private List<TopicResponse> groupResponses(List<TopicEntity> groups, Long actor) {
        groups =
            groups.stream()
                .filter(group ->
                    isDefault(group)
                        || groupUserMapper
                        .selectUserIds(group.getId())
                        .contains(actor))
                .toList();
        if (groups.isEmpty()) {
            return List.of();
        }
        List<Long> visibleTopicIds = groups.stream().map(TopicEntity::getId).toList();
        Map<Long, TopicLatestMessageRow> latestByTopic =
            messageMapper.selectLatestByTopicIds(visibleTopicIds).stream()
                .collect(
                    Collectors.toMap(
                        TopicLatestMessageRow::getTopicId, Function.identity()));
        Map<Long, Long> unreadByTopic = countUnread(visibleTopicIds, actor);
        Map<Long, Long> mentionUnreadByTopic = countMentionUnread(visibleTopicIds, actor);
        Map<Long, Boolean> pinnedByTopic = countPinned(visibleTopicIds, actor);
        return groups.stream()
            .map(group -> {
                TopicResponse response =
                    toResponse(
                        group,
                        latestByTopic.get(group.getId()),
                        unreadByTopic.get(group.getId()));
                response.setMentionedUnread(
                    mentionUnreadByTopic.getOrDefault(group.getId(), 0L));
                response.setPinned(pinnedByTopic.getOrDefault(group.getId(), false));
                return response;
            })
            .toList();
    }

    private Map<Long, Long> countUnread(List<Long> topicIds, Long actor) {
        return messageMapper.countUnreadByTopicIds(topicIds, actor).stream()
            .collect(Collectors.toMap(TopicUnreadRow::getTopicId, TopicUnreadRow::getUnread));
    }

    private Map<Long, Long> countMentionUnread(List<Long> topicIds, Long actor) {
        // mentions 里的 id 以十进制字符串存储，JSON 匹配需要同形字符串参数。
        return messageMapper
            .countMentionUnreadByTopicIds(topicIds, actor, actor.toString())
            .stream()
            .collect(Collectors.toMap(TopicUnreadRow::getTopicId, TopicUnreadRow::getUnread));
    }

    private Map<Long, Boolean> countPinned(List<Long> topicIds, Long actor) {
        return userTopicPreferenceMapper.selectPinnedTopicIds(actor, topicIds).stream()
            .collect(Collectors.toMap(Function.identity(), gid -> true));
    }

    public TopicResponse get(Long actor, Long projectId, Long topicId) {
        TopicEntity group = requireTopic(projectId, topicId, actor);
        return groupResponses(List.of(group), actor).getFirst();
    }

    @Transactional
    public TopicResponse update(Long actor, Long projectId, Long topicId, TopicUpdateRequest body) {
        TopicEntity group = requireTopic(projectId, topicId, actor);
        if (!group.getCreatedBy().equals(actor)) {
            access.requireProjectAdmin(projectId, actor);
        }
        if (body.getTitle() != null && body.getTitle().isBlank()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "TOPIC_TITLE_REQUIRED", "Topic 名称不能为空");
        }
        if (body.getTitle() == null) {
            return get(actor, projectId, topicId);
        }
        groupMapper.update(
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
        TopicEntity group = requireTopic(projectId, topicId, actor);
        List<TopicMemberResponse> members = new ArrayList<>();
        boolean defaultTopic = isDefault(group);
        var userMembers =
            defaultTopic
                ? projectMemberMapper.selectMembers(projectId)
                : groupUserMapper.selectMembers(topicId);
        userMembers.stream()
            .map(m ->
                new TopicMemberResponse(
                    m.getUserId().toString(),
                    m.getDisplayName(),
                    m.getAvatarUrl(),
                    null,
                    "USER"))
            .forEach(members::add);
        groupAgentMapper.selectAgents(topicId).stream()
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
        TopicEntity group = requireTopicInProject(projectId, topicId);
        if (!isDefault(group) && !groupUserMapper.selectUserIds(topicId).contains(actor)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        return group;
    }

    /**
     * 群专属能力（成员、资料、Topic 记忆）的入口：私聊会话在这里按不存在处理。
     */
    public TopicEntity requireTopic(Long projectId, Long topicId, Long actor) {
        TopicEntity group = requireTopicMember(projectId, topicId, actor);
        if (group.isDirect()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        return group;
    }

    /**
     * 发送消息与 Agent 回复前校验：传入的 Agent 必须是本Topic 成员。
     */
    public void requireTopicAgent(Long topicId, Long agentId) {
        if (agentId == null || !groupAgentMapper.selectAgentIds(topicId).contains(agentId)) {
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
     * Topic 内 Agent 成员 ID；只有它们在群中被 @ 时才启动运行。
     */
    public List<Long> groupAgentIds(Long topicId) {
        return groupAgentMapper.selectAgentIds(topicId);
    }

    /**
     * 会话的实时推送目标：默认 Topic是全部项目成员，Topic与私聊是 topic_users 成员。
     * 只做推送寻址，不校验调用者权限。
     */
    public Set<Long> memberUserIds(Long topicId) {
        TopicEntity group = groupMapper.selectById(topicId);
        if (group == null) {
            return Set.of();
        }
        if (isDefault(group)) {
            return projectMemberMapper.selectMembers(group.getProjectId()).stream()
                .map(member -> member.getUserId())
                .collect(Collectors.toSet());
        }
        return Set.copyOf(groupUserMapper.selectUserIds(topicId));
    }

    private String id(Long value) {
        return value == null ? null : value.toString();
    }

    @Transactional
    public TopicReadResponse markRead(Long actor, Long projectId, Long topicId) {
        requireTopic(projectId, topicId, actor);
        return advanceRead(actor, topicId);
    }

    /**
     * 把一个会话的已读游标推进到最新消息，Topic和私聊共用同一张游标表。
     */
    @Transactional
    public TopicReadResponse advanceRead(Long actor, Long conversationId) {
        // 游标写入由 GREATEST 保证并发幂等。
        long latest = nextReadSequence(conversationId);
        groupReadStateMapper.upsertSequence(actor, conversationId, latest);
        return new TopicReadResponse(id(conversationId), latest, 0L);
    }

    private long nextReadSequence(Long topicId) {
        Long next = messageMapper.nextSequence(topicId);
        return (next == null || next <= 1) ? 0L : next - 1;
    }

    @Transactional
    public TopicPinResponse setPinned(Long actor, Long projectId, Long topicId, boolean pinned) {
        requireTopic(projectId, topicId, actor);
        userTopicPreferenceMapper.upsertPin(actor, topicId, pinned);
        return new TopicPinResponse(id(topicId), pinned);
    }

    private TopicEntity requireTopicInProject(Long projectId, Long topicId) {
        TopicEntity group = groupMapper.selectById(topicId);
        if (group == null || !group.getProjectId().equals(projectId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "Topic 不存在或无权访问");
        }
        return group;
    }

    private TopicResponse toResponse(TopicEntity g) {
        return toResponse(g, null, null);
    }

    private TopicResponse toResponse(
        TopicEntity g, TopicLatestMessageRow latest, Long unreadCount) {
        TopicLatestMessage latestMessage =
            latest == null
                ? null
                : new TopicLatestMessage(
                latest.getSenderName(), latest.getText(), latest.getMessageType());
        long members =
            (isDefault(g)
                ? projectMemberMapper.countMembers(g.getProjectId())
                : groupUserMapper.selectUserIds(g.getId()).size())
                + groupAgentMapper.countAgents(g.getId());
        TopicResponse response =
            new TopicResponse(
                g.getId().toString(),
                g.getProjectId().toString(),
                g.getName(),
                id(g.getCreatedBy()),
                iso(g.getLastMessageAt()),
                iso(g.getLastMessageAt() != null ? g.getLastMessageAt() : g.getCreatedAt()),
                latestMessage,
                iso(g.getCreatedAt()),
                members,
                unreadCount == null ? 0L : unreadCount,
                0L,
                false,
                isDefault(g));
        return response;
    }

    private boolean isDefault(TopicEntity group) {
        return Boolean.TRUE.equals(group.getDefaultTopic());
    }

    /**
     * 项目成员可以创建 Topic，创建者自动加入，邀请范围限于项目成员和项目内的 Agent。
     */
    @Transactional
    public TopicResponse create(Long actor, Long projectId, TopicCreateRequest body) {
        access.requireProjectMember(projectId, actor);
        TopicEntity group = new TopicEntity();
        group.setProjectId(projectId);
        group.setCreatedBy(actor);
        group.setDefaultTopic(false);
        group.setName(body.getTitle().trim());
        group.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        validateInvites(projectId, body.getUserIds(), body.getAgentIds());
        groupMapper.insert(group);
        groupUserMapper.insertUser(group.getId(), actor);
        addMembers(group.getId(), body.getUserIds());
        body.getAgentIds().forEach(agentId -> groupAgentMapper.insertAgent(group.getId(), agentId));
        eventService.publish(
            projectId,
            group.getId(),
            "topic.created",
            id(group.getId()),
            Map.of("projectId", id(projectId), "topicId", id(group.getId())));
        return toResponse(group);
    }

    @Transactional
    public List<TopicMemberResponse> invite(
        Long actor, Long projectId, Long topicId, TopicInviteRequest body) {
        TopicEntity group = requireTopic(projectId, topicId, actor);
        validateInvites(projectId, body.getUserIds(), body.getAgentIds());
        // 默认 Topic的用户随项目同步，只需追加 Agent。
        addMembers(topicId, isDefault(group) ? List.of() : body.getUserIds());
        body.getAgentIds().forEach(agentId -> groupAgentMapper.insertAgent(topicId, agentId));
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
        users.stream().distinct().forEach(userId -> groupUserMapper.insertUser(topicId, userId));
    }

    private String iso(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }
}
