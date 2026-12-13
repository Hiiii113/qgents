package qg.qgent.chat.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.chat.dto.TopicPinResponse;
import qg.qgent.chat.dto.TopicResponse;
import qg.qgent.chat.dto.TopicUpdateRequest;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.TopicReadStateMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.view.TopicLatestMessageRow;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;

/** Topic置顶（个人偏好持久化）：列表返回 pinned、setPinned 幂等 upsert、非项目成员 403。 */
class TopicPinServiceTest {

    private final TopicMapper groupMapper = mock(TopicMapper.class);
    private final ProjectMemberMapper projectMemberMapper = mock(ProjectMemberMapper.class);
    private final MessageMapper messageMapper = mock(MessageMapper.class);
    private final TopicReadStateMapper groupReadStateMapper = mock(TopicReadStateMapper.class);
    private final UserTopicPreferenceMapper userTopicPreferenceMapper =
            mock(UserTopicPreferenceMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final EventService eventService = mock(EventService.class);

    private final TopicService service =
            new TopicService(
                    groupMapper,
                    projectMemberMapper,
                    mock(qg.qgent.chat.mapper.TopicUserMapper.class),
                    messageMapper,
                    groupReadStateMapper,
                    userTopicPreferenceMapper,
                    access,
                    eventService,
                    mock(qg.qgent.chat.mapper.TopicAgentMapper.class),
                    mock(qg.qgent.agent.service.AgentService.class));

    private final Long projectId = TestIds.next();
    private final Long creator = TestIds.next();
    private final Long memberA = TestIds.next();
    private final Long topicId = TestIds.next();

    private TopicEntity projectChat() {
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        group.setCreatedBy(creator);
        return group;
    }

    @BeforeEach
    void stubDefaults() {
        when(groupMapper.selectById(topicId)).thenReturn(projectChat());
        when(projectMemberMapper.countMembers(projectId)).thenReturn(0L);
    }

    @Test
    void listMarksPinnedTopics() {
        when(groupMapper.listByProject(projectId)).thenReturn(List.of(projectChat()));
        when(messageMapper.selectLatestByTopicIds(List.of(topicId))).thenReturn(List.of());
        when(messageMapper.countUnreadByTopicIds(List.of(topicId), memberA)).thenReturn(List.of());
        when(messageMapper.countMentionUnreadByTopicIds(
                        List.of(topicId), memberA, memberA.toString()))
                .thenReturn(List.of());
        when(userTopicPreferenceMapper.selectPinnedTopicIds(memberA, List.of(topicId)))
                .thenReturn(List.of(topicId));

        List<TopicResponse> groups = service.list(memberA, projectId);

        assertEquals(1, groups.size());
        assertTrue(groups.get(0).getPinned());
        verify(userTopicPreferenceMapper).selectPinnedTopicIds(memberA, List.of(topicId));
    }

    @Test
    void listDefaultsUnpinnedTopicsToFalse() {
        when(groupMapper.listByProject(projectId)).thenReturn(List.of(projectChat()));
        when(messageMapper.selectLatestByTopicIds(List.of(topicId))).thenReturn(List.of());
        when(messageMapper.countUnreadByTopicIds(List.of(topicId), memberA)).thenReturn(List.of());
        when(messageMapper.countMentionUnreadByTopicIds(
                        List.of(topicId), memberA, memberA.toString()))
                .thenReturn(List.of());
        // 默认 stub：selectPinnedTopicIds 返回空 → 未置顶
        when(userTopicPreferenceMapper.selectPinnedTopicIds(memberA, List.of(topicId)))
                .thenReturn(List.of());

        List<TopicResponse> groups = service.list(memberA, projectId);

        assertEquals(1, groups.size());
        assertFalse(groups.get(0).getPinned());
    }

    @Test
    void detailIncludesLatestMessageAndPersonalPin() {
        TopicLatestMessageRow latest = new TopicLatestMessageRow();
        latest.setTopicId(topicId);
        latest.setSenderName("助手");
        latest.setText("已完成修改");
        latest.setMessageType("TEXT");
        when(messageMapper.selectLatestByTopicIds(List.of(topicId))).thenReturn(List.of(latest));
        when(userTopicPreferenceMapper.selectPinnedTopicIds(memberA, List.of(topicId)))
                .thenReturn(List.of(topicId));

        TopicResponse response = service.get(memberA, projectId, topicId);

        assertEquals("已完成修改", response.getLatestMessage().getText());
        assertTrue(response.getPinned());
    }

    @Test
    void updateRejectsBlankTitleWithoutWritingOrPublishing() {
        TopicUpdateRequest body = new TopicUpdateRequest();
        body.setTitle("  ");

        ApiException error =
                assertThrows(
                        ApiException.class,
                        () -> service.update(creator, projectId, topicId, body));

        assertEquals("TOPIC_TITLE_REQUIRED", error.code());
        org.mockito.Mockito.verifyNoInteractions(eventService);
    }

    @Test
    void setPinnedUpsertsAndReturnsStatus() {
        TopicPinResponse response = service.setPinned(creator, projectId, topicId, true);

        assertEquals(topicId.toString(), response.getTopicId());
        assertTrue(response.getPinned());
        verify(userTopicPreferenceMapper).upsertPin(creator, topicId, true);
    }

    @Test
    void setPinnedUnpinUpsertsFalse() {
        TopicPinResponse response = service.setPinned(creator, projectId, topicId, false);

        assertEquals(topicId.toString(), response.getTopicId());
        assertFalse(response.getPinned());
        verify(userTopicPreferenceMapper).upsertPin(creator, topicId, false);
    }

    @Test
    void setPinnedRequiresProjectMember() {
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_MEMBER_REQUIRED", "需要项目成员身份"))
                .when(access)
                .requireProjectMember(projectId, memberA);

        ApiException error =
                assertThrows(
                        ApiException.class,
                        () -> service.setPinned(memberA, projectId, topicId, true));

        assertEquals(HttpStatus.FORBIDDEN, error.status());
        verify(userTopicPreferenceMapper, never()).upsertPin(any(), any(), anyBoolean());
    }

    @Test
    void setPinnedRejectsTopicNotInProject() {
        // 群不属于该项目：requireTopicInProject 抛 404
        when(groupMapper.selectById(topicId)).thenReturn(null);

        ApiException error =
                assertThrows(
                        ApiException.class,
                        () -> service.setPinned(creator, projectId, topicId, true));

        assertEquals(HttpStatus.NOT_FOUND, error.status());
        verify(userTopicPreferenceMapper, never()).upsertPin(any(), any(), anyBoolean());
    }
}
