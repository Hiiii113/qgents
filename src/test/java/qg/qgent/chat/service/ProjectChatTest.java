package qg.qgent.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.TopicCreateRequest;
import qg.qgent.chat.dto.TopicInviteRequest;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.*;
import qg.qgent.chat.mapper.*;
import qg.qgent.chat.mapper.view.TopicAgentRow;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.event.ProjectCreatedEvent;
import qg.qgent.project.mapper.*;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.*;

class ProjectChatTest {
    private final TopicMapper groups = mock(TopicMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final TopicUserMapper users = mock(TopicUserMapper.class);
    private final TopicAgentMapper groupAgents = mock(TopicAgentMapper.class);
    private final AgentService agents = mock(AgentService.class);
    private final ProjectMemberMapper projectMembers = mock(ProjectMemberMapper.class);
    private final TopicService service =
            new TopicService(
                    groups,
                    projectMembers,
                    users,
                    mock(MessageMapper.class),
                    new ConversationState(mock(MessageMapper.class), mock(TopicReadStateMapper.class)),
                    mock(UserTopicPreferenceMapper.class),
                    access,
                    mock(EventService.class),
                    groupAgents,
                    agents);

    @org.junit.jupiter.api.BeforeEach
    void assignGeneratedTopicIds() {
        when(groups.insert(any(TopicEntity.class)))
                .thenAnswer(call -> {
                    call.getArgument(0, TopicEntity.class).setId(TestIds.next());
                    return 1;
                });
    }

    @Test
    void projectCreationCreatesOneDefaultChatWithTheProjectsOwnAgent() {
        Long projectId = TestIds.next();
        Long actor = TestIds.next();
        Long agentId = TestIds.next();
        AgentEntity agent = new AgentEntity();
        agent.setId(agentId);
        agent.setProjectId(projectId);
        when(agents.defaultAgent(projectId)).thenReturn(agent);
        TopicEntity[] stored = new TopicEntity[1];
        when(groups.insert(any(TopicEntity.class)))
                .thenAnswer(call -> {
                    stored[0] = call.getArgument(0);
                    stored[0].setId(TestIds.next());
                    return 1;
                });
        when(groups.selectById(any())).thenAnswer(call -> stored[0]);
        service.onProjectCreated(new ProjectCreatedEvent(projectId, "项目", actor));
        when(groups.selectOne(any())).thenReturn(stored[0]);
        assertThat(service.ensureProjectTopic(projectId, actor, "项目").getId())
                .isEqualTo(stored[0].getId().toString());
        verify(groups).insert(any(TopicEntity.class));
        verify(groupAgents).insertAgent(stored[0].getId(), agentId);
        assertThat(stored[0].getProjectId()).isEqualTo(projectId);
    }

    @Test
    void projectMemberCanAccessChatWithoutSeparateTopicMembership() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), actor = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        when(groups.selectById(topicId)).thenReturn(group);
        service.requireTopicMember(projectId, topicId, actor);
        verify(access).requireProjectMember(projectId, actor);
    }

    @Test
    void membersListAgentsByTheirRealIdentity() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), actor = TestIds.next();
        Long agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setDefaultTopic(true);
        when(groups.selectById(topicId)).thenReturn(group);
        TopicAgentRow agent = new TopicAgentRow();
        agent.setAgentId(agentId);
        agent.setName("项目助手");
        agent.setAvatarUrl("https://cdn.example.com/agent.png");
        when(groupAgents.selectAgents(topicId)).thenReturn(List.of(agent));

        var members = service.members(actor, projectId, topicId);

        assertThat(members)
                .anySatisfy(member -> {
                    assertThat(member.getId()).isEqualTo(agentId.toString());
                    assertThat(member.getDisplayName()).isEqualTo("项目助手");
                    assertThat(member.getMemberType()).isEqualTo("AGENT");
                    assertThat(member.getAvatarUrl())
                            .isEqualTo("https://cdn.example.com/agent.png");
                });
    }

    @Test
    void newTopicIncludesCreatorAndSelectedUsersAndAgents() {
        Long projectId = TestIds.next(), actor = TestIds.next(), teammate = TestIds.next();
        Long agentId = TestIds.next();
        TopicCreateRequest body = new TopicCreateRequest();
        body.setTitle("  方案讨论  ");
        body.setUserIds(List.of(teammate));
        body.setAgentIds(List.of(agentId));
        var response = service.create(actor, projectId, body);
        ArgumentCaptor<TopicEntity> saved = ArgumentCaptor.forClass(TopicEntity.class);
        verify(groups).insert(saved.capture());
        assertThat(saved.getValue().getDefaultTopic()).isFalse();
        assertThat(response.getTitle()).isEqualTo("方案讨论");
        assertThat(
                        new com.fasterxml.jackson.databind.ObjectMapper()
                                .valueToTree(response)
                                .has("description"))
                .isFalse();
        verify(users).insertUser(saved.getValue().getId(), actor);
        verify(users).insertUser(saved.getValue().getId(), teammate);
        verify(groupAgents).insertAgent(saved.getValue().getId(), agentId);
        verify(agents).requireProjectAgents(projectId, List.of(agentId));
        verify(access).requireProjectMember(projectId, teammate);
    }

    @Test
    void newTopicRequiresInvitedMembershipAndIsHiddenFromOthers() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), actor = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setDefaultTopic(false);
        when(groups.selectById(topicId)).thenReturn(group);
        when(groups.listVisibleByProject(projectId, actor)).thenReturn(List.of());
        when(users.selectUserIds(topicId)).thenReturn(List.of(TestIds.next()));
        assertThatThrownBy(() -> service.requireTopicMember(projectId, topicId, actor))
                .isInstanceOf(ApiException.class);
        assertThat(service.list(actor, projectId)).isEmpty();
        when(users.selectUserIds(topicId)).thenReturn(List.of(actor));
        service.requireTopicMember(projectId, topicId, actor);
    }

    @Test
    void inviteAddsMembersToExistingTopicWithoutChangingItsIdentity() {
        Long projectId = TestIds.next(),
                topicId = TestIds.next(),
                actor = TestIds.next(),
                teammate = TestIds.next();
        Long agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setDefaultTopic(false);
        when(groups.selectById(topicId)).thenReturn(group);
        when(users.selectUserIds(topicId)).thenReturn(List.of(actor));
        TopicInviteRequest body = new TopicInviteRequest();
        body.setUserIds(List.of(teammate));
        body.setAgentIds(List.of(agentId));
        service.invite(actor, projectId, topicId, body);
        verify(users).insertUser(topicId, teammate);
        verify(groupAgents).insertAgent(topicId, agentId);
        verify(agents).requireProjectAgents(projectId, List.of(agentId));
        verify(groups, never()).insert(any(TopicEntity.class));
    }

    @Test
    void rejectsAgentFromAnotherProjectBeforeSavingTopic() {
        Long projectId = TestIds.next(), actor = TestIds.next(), foreignAgentId = TestIds.next();
        doThrow(
                        new ApiException(
                                org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                                "INVALID_TOPIC_AGENT",
                                "只能邀请本项目内的 Agent"))
                .when(agents)
                .requireProjectAgents(projectId, List.of(foreignAgentId));
        TopicCreateRequest body = new TopicCreateRequest();
        body.setTitle("讨论");
        body.setAgentIds(List.of(foreignAgentId));
        assertThatThrownBy(() -> service.create(actor, projectId, body))
                .isInstanceOf(ApiException.class);
        verify(groups, never()).insert(any(TopicEntity.class));
        verify(groupAgents, never()).insertAgent(any(), any());
    }

    @Test
    void groupAgentRepliesOnlyForAgentsInThatTopic() {
        Long topicId = TestIds.next(), agentId = TestIds.next();
        when(groupAgents.selectAgentIds(topicId)).thenReturn(List.of(agentId));
        service.requireTopicAgent(topicId, agentId);

        assertThatThrownBy(() -> service.requireTopicAgent(topicId, TestIds.next()))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("AGENT_NOT_IN_TOPIC"));
    }
}
