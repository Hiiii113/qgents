package qg.qgent.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.TopicAgentMapper;
import qg.qgent.chat.mapper.TopicReadStateMapper;
import qg.qgent.chat.mapper.TopicUserMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;

/**
 * 私聊会话与Topic共用 topics 行，但群专属能力必须把它当成不存在：
 * 群资料/成员/邀请/置顶/已读、Topic 记忆都读不到私聊。
 */
class DirectConversationIsolationTest {

    private final TopicMapper groups = mock(TopicMapper.class);
    private final TopicUserMapper groupUsers = mock(TopicUserMapper.class);
    private final TopicAgentMapper groupAgents = mock(TopicAgentMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);

    private final TopicService service =
            new TopicService(
                    groups,
                    mock(ProjectMemberMapper.class),
                    groupUsers,
                    mock(MessageMapper.class),
                    new ConversationState(mock(MessageMapper.class), mock(TopicReadStateMapper.class)),
                    mock(UserTopicPreferenceMapper.class),
                    access,
                    mock(EventService.class),
                    groupAgents,
                    mock(qg.qgent.agent.service.AgentService.class));

    private final Long projectId = TestIds.next();
    private final Long actor = TestIds.next();

    @Test
    void groupEndpointsTreatADirectConversationAsMissing() {
        Long conversationId = TestIds.next();
        when(groups.selectById(conversationId)).thenReturn(direct(conversationId));
        when(groupUsers.selectUserIds(conversationId)).thenReturn(List.of(actor));

        ApiException denied =
                catchThrowableOfType(
                        () -> service.requireTopic(projectId, conversationId, actor),
                        ApiException.class);

        assertThat(denied.code()).isEqualTo("TOPIC_NOT_FOUND");
        assertThat(denied.status()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
    }

    @Test
    void realTopicsKeepWorkingThroughTheSameMembershipCheck() {
        Long topicId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setKind(TopicEntity.KIND_TOPIC);
        when(groups.selectById(topicId)).thenReturn(group);
        when(groupUsers.selectUserIds(topicId)).thenReturn(List.of(actor));

        assertThat(service.requireTopic(projectId, topicId, actor).getId()).isEqualTo(topicId);
    }

    private TopicEntity direct(Long conversationId) {
        TopicEntity conversation = new TopicEntity();
        conversation.setId(conversationId);
        conversation.setProjectId(projectId);
        conversation.setKind(TopicEntity.KIND_DIRECT);
        conversation.setDefaultTopic(false);
        conversation.setName("私聊");
        return conversation;
    }
}
