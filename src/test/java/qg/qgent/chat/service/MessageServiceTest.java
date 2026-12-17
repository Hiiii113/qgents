package qg.qgent.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.web.ApiException;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.TestIds;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

/** Topic消息的发送、引用与 Agent 身份验证。 */
class MessageServiceTest {

    @BeforeEach
    void initializeMetadataBeforeEachTest() {
        initializeMybatisMetadata();
    }

    private static void initializeMybatisMetadata() {
        if (TableInfoHelper.getTableInfo(TopicEntity.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), "MessageServiceTest"),
                    TopicEntity.class);
        }
        if (TableInfoHelper.getTableInfo(MessageEntity.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), "MessageServiceTest"),
                    MessageEntity.class);
        }
    }

    @Test
    void agentCannotReplyInTopicItHasNotJoined() {
        Long topicId = TestIds.next(), agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(TestIds.next());
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        TopicService groupService = mock(TopicService.class);
        when(groups.selectOne(any())).thenReturn(group);
        doThrow(
                        new ApiException(
                                HttpStatus.UNPROCESSABLE_ENTITY,
                                "AGENT_NOT_IN_TOPIC",
                                "Agent 未加入当前Topic"))
                .when(groupService)
                .requireTopicAgent(topicId, agentId);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        groupService,
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));
        assertThatThrownBy(() -> service.sendAsAgent(agentId, topicId, new MessageSendRequest()))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("AGENT_NOT_IN_TOPIC"));
        verifyNoInteractions(messages);
    }

    @Test
    void replyInAnotherProjectsTopicFailsBeforeWriting() {
        Long topicId = TestIds.next();
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));

        assertThatThrownBy(() ->
                        service.sendAsAgent(TestIds.next(), topicId, new MessageSendRequest()))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("TOPIC_NOT_FOUND"));
        verifyNoInteractions(messages);
    }

    @Test
    void codeMessageTypeIsRejectedBeforeSaving() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        when(groups.selectOne(any())).thenReturn(group);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));
        MessageSendRequest request = new MessageSendRequest();
        request.setType("CODE");
        request.setContent(Map.of("language", "java", "code", "return 42;"));

        assertThatThrownBy(() -> service.send(TestIds.next(), projectId, topicId, request))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("MESSAGE_TYPE_INVALID"));
        verify(messages, never()).insert(any(MessageEntity.class));
    }

    @Test
    void mentioningAgentOutsideTheTopicIsRejectedBeforeSaving() {
        Long projectId = TestIds.next(),
                topicId = TestIds.next(),
                actor = TestIds.next(),
                agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        TopicService groupService = mock(TopicService.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        when(groups.selectOne(any())).thenReturn(group);
        doThrow(
                        new ApiException(
                                HttpStatus.UNPROCESSABLE_ENTITY,
                                "AGENT_NOT_IN_TOPIC",
                                "Agent 未加入当前Topic"))
                .when(groupService)
                .requireActiveTopicAgent(projectId, topicId, agentId);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        groupService,
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        publisher);
        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(Map.of("text", "@助手 看下这个"));
        Mention agent = new Mention();
        agent.setType("AGENT");
        agent.setId(agentId);
        request.setMentions(List.of(agent));

        assertThatThrownBy(() -> service.send(actor, projectId, topicId, request))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("AGENT_NOT_IN_TOPIC"));
        verify(messages, never()).insert(any(MessageEntity.class));
        verifyNoInteractions(publisher);
    }

    @Test
    void mentioningDisabledAgentIsRejectedBeforeSaving() {
        Long projectId = TestIds.next(),
                topicId = TestIds.next(),
                actor = TestIds.next(),
                agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        TopicService groupService = mock(TopicService.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        when(groups.selectOne(any())).thenReturn(group);
        doThrow(
                        new ApiException(
                                HttpStatus.UNPROCESSABLE_ENTITY,
                                "AGENT_NOT_ACTIVE",
                                "Agent 未启用或不属于本项目"))
                .when(groupService)
                .requireActiveTopicAgent(projectId, topicId, agentId);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        groupService,
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        publisher);
        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(Map.of("text", "@助手 看下这个"));
        Mention agent = new Mention();
        agent.setType("AGENT");
        agent.setId(agentId);
        request.setMentions(List.of(agent));

        assertThatThrownBy(() -> service.send(actor, projectId, topicId, request))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("AGENT_NOT_ACTIVE"));
        verify(messages, never()).insert(any(MessageEntity.class));
        verifyNoInteractions(publisher);
    }

    @Test
    void agentReplyCarriesItsOwnIdentityAndStructuredSender() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long agentId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        AgentEntity agent = new AgentEntity();
        agent.setId(agentId);
        agent.setName("项目助手");
        AgentMapper agentMapper = mock(AgentMapper.class);
        when(agentMapper.selectBatchIds(any())).thenReturn(List.of(agent));
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        when(groups.selectOne(any())).thenReturn(group);
        when(messages.nextSequence(topicId)).thenReturn(1L);
        AtomicReference<MessageEntity> inserted = new AtomicReference<>();
        when(messages.insert(any(MessageEntity.class)))
                .thenAnswer(invocation -> {
                    inserted.set(invocation.getArgument(0));
                    inserted.get().setId(TestIds.next());
                    return 1;
                });
        when(messages.selectById(any())).thenAnswer(invocation -> inserted.get());
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                agentMapper,
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));
        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(Map.of("text", "任务更新"));

        MessageResponse response = service.sendAsAgent(agentId, topicId, request);

        ArgumentCaptor<MessageEntity> captured = ArgumentCaptor.forClass(MessageEntity.class);
        verify(messages).insert(captured.capture());
        assertThat(captured.getValue().getSenderAgentId()).isEqualTo(agentId);
        assertThat(captured.getValue().getAuthorUserId()).isNull();
        assertThat(response.getSenderType()).isEqualTo("AGENT");
        assertThat(response.getSenderName()).isEqualTo("项目助手");
        assertThat(response.getSenderId()).isEqualTo(agentId.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void userMessageRetryDoesNotRepeatAgentOrUserMentionEvents(boolean originallyMentioned) {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long actor = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        when(groups.selectOne(any())).thenReturn(group);
        when(messages.nextSequence(topicId)).thenReturn(1L);
        AtomicReference<MessageEntity> stored = new AtomicReference<>();
        when(messages.selectOne(any())).thenAnswer(invocation -> stored.get());
        when(messages.insert(any(MessageEntity.class)))
                .thenAnswer(invocation -> {
                    stored.set(invocation.getArgument(0));
                    stored.get().setId(TestIds.next());
                    return 1;
                });
        when(messages.selectById(any())).thenAnswer(invocation -> stored.get());
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        publisher);
        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(Map.of("text", "@编排助手 补齐邮箱登录功能"));
        Mention agent = new Mention();
        Mention user = new Mention();
        user.setType("USER");
        user.setId(TestIds.next());
        request.setMentions(originallyMentioned ? List.of(agent, user) : List.of());
        request.setClientMessageId("message-" + TestIds.next());

        MessageResponse first = service.send(actor, projectId, topicId, request);
        MessageResponse second = service.send(actor, projectId, topicId, request);
        request.setMentions(List.of(agent));
        MessageResponse changedRetry = service.send(actor, projectId, topicId, request);

        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(changedRetry.getId()).isEqualTo(first.getId());
        verify(messages, times(1)).insert(any(MessageEntity.class));
        // 幂等重试不再重复发布提及事件。
        if (!originallyMentioned) {
            verify(publisher, never()).publishEvent(any(MessageSentEvent.class));
            verifyNoMoreInteractions(publisher);
            return;
        }
        MessageSentEvent event =
                new MessageSentEvent(
                        actor,
                        projectId,
                        topicId,
                        Long.valueOf(first.getId()),
                        first.getSequence(),
                        List.of(agent, user));
        verify(publisher).publishEvent(event);
        verifyNoMoreInteractions(publisher);
    }

    @Test
    void duplicateInsertReturnsExistingMessageWithoutMentionEvent() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        MessageEntity existing = new MessageEntity();
        existing.setId(TestIds.next());
        existing.setTopicId(topicId);
        existing.setSequenceNo(1L);
        existing.setMessageType("TEXT");
        existing.setContent("{\"text\":\"原消息\"}");
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        when(groups.selectOne(any())).thenReturn(group);
        when(messages.selectOne(any())).thenReturn(null, existing);
        when(messages.nextSequence(topicId)).thenReturn(2L);
        when(messages.insert(any(MessageEntity.class)))
                .thenThrow(new DuplicateKeyException("duplicate"));
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        publisher);
        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(Map.of("text", "重试"));
        request.setClientMessageId("duplicate-message");
        Mention agent = new Mention();
        request.setMentions(List.of(agent));

        MessageResponse response = service.send(TestIds.next(), projectId, topicId, request);

        assertThat(response.getId()).isEqualTo(existing.getId().toString());
        verifyNoInteractions(publisher);
    }

    @Test
    void replyStoresOnlyTextAndOriginalMessageId() {
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        TopicEntity group = new TopicEntity();
        Long topicId = TestIds.next();
        Long agentId = TestIds.next();
        group.setId(topicId);
        group.setProjectId(TestIds.next());
        when(groups.selectOne(any())).thenReturn(group);
        when(messages.nextSequence(topicId)).thenReturn(1L);
        AtomicReference<MessageEntity> inserted = new AtomicReference<>();
        when(messages.insert(any(MessageEntity.class)))
                .thenAnswer(invocation -> {
                    inserted.set(invocation.getArgument(0));
                    inserted.get().setId(TestIds.next());
                    return 1;
                });
        when(messages.selectById(any())).thenAnswer(invocation -> inserted.get());
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));

        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(Map.of("text", "这里回复正文"));
        request.setReplyToId(TestIds.next());
        MessageEntity quoted = new MessageEntity();
        quoted.setTopicId(topicId);
        when(messages.selectById(request.getReplyToId())).thenReturn(quoted);

        MessageResponse response = service.sendAsAgent(agentId, topicId, request);

        ArgumentCaptor<MessageEntity> captured = ArgumentCaptor.forClass(MessageEntity.class);
        verify(messages).insert(captured.capture());
        String storedContent = captured.getValue().getContent();
        assertThat(storedContent).isEqualTo("{\"text\":\"这里回复正文\"}");
        assertThat(response.getType()).isEqualTo("TEXT");
        assertThat(response.getReplyToId()).isEqualTo(request.getReplyToId().toString());
        assertThat(response.getContent()).containsOnlyKeys("text");
    }

    @Test
    void plainJsonTextIsNotInterpretedAsAnExecutionEnvelope() {
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        TopicEntity group = new TopicEntity();
        Long topicId = TestIds.next();
        Long agentId = TestIds.next();
        group.setId(topicId);
        group.setProjectId(TestIds.next());
        when(groups.selectOne(any())).thenReturn(group);
        when(messages.nextSequence(topicId)).thenReturn(1L);
        AtomicReference<MessageEntity> inserted = new AtomicReference<>();
        when(messages.insert(any(MessageEntity.class)))
                .thenAnswer(invocation -> {
                    inserted.set(invocation.getArgument(0));
                    inserted.get().setId(TestIds.next());
                    return 1;
                });
        when(messages.selectById(any())).thenAnswer(invocation -> inserted.get());
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));

        MessageSendRequest request = new MessageSendRequest();
        request.setType("TEXT");
        request.setContent(
                Map.of(
                        "text",
                        "{\"quotedMessageId\":\"example\",\"quotedText\":\"text\",\"replyText\":\"reply\"}"));

        MessageResponse response = service.sendAsAgent(agentId, topicId, request);

        assertThat(response.getContent()).isEqualTo(request.getContent());
        assertThat(response.getReplyToId()).isNull();
    }

    @Test
    void incrementalMessagesAreReadAfterCursorInAscendingOrder() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long actor = TestIds.next();
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        TopicService groupService = mock(TopicService.class);
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        when(groups.selectById(topicId)).thenReturn(group);
        MessageEntity first = message(topicId, 11L, "第一条");
        MessageEntity second = message(topicId, 12L, "第二条");
        when(messages.selectAfterSequence(topicId, 10L, 3)).thenReturn(List.of(first, second));

        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        groupService,
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));

        var page = service.listAfterSequence(actor, projectId, topicId, 10L, 2);

        assertThat(page.getData())
                .extracting(MessageResponse::getSequence)
                .containsExactly(11L, 12L);
        assertThat(page.getPage().isHasMore()).isFalse();
        verify(groupService).requireTopic(projectId, topicId, actor);
        verify(messages).selectAfterSequence(topicId, 10L, 3);
    }

    @Test
    void incrementalMessagesRejectNegativeCursorBeforeQuery() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        TopicEntity group = new TopicEntity();
        group.setId(topicId);
        group.setProjectId(projectId);
        MessageMapper messages = mock(MessageMapper.class);
        TopicMapper groups = mock(TopicMapper.class);
        when(groups.selectById(topicId)).thenReturn(group);
        MessageService service =
                new MessageService(
                        messages,
                        groups,
                        mock(DirectConversationMapper.class),
                        mock(UserMapper.class),
                        mock(TopicService.class),
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        new MessageViews(
                                mock(UserMapper.class),
                                mock(AgentMapper.class),
                                mock(AttachmentService.class),
                                new ObjectMapper()),
                        mock(ApplicationEventPublisher.class));

        assertThatThrownBy(() ->
                        service.listAfterSequence(TestIds.next(), projectId, topicId, -1, 100))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("INVALID_MESSAGE_CURSOR"));
        verify(messages, never()).selectAfterSequence(any(), anyLong(), anyInt());
    }

    @Test
    void historyPageBatchesPreviewsAndBindsCursorToTopic() {
        Long projectId = TestIds.next(), topicId = TestIds.next(), actor = TestIds.next();
        MessageMapper messages = mock(MessageMapper.class);
        TopicService groupService = mock(TopicService.class);
        UserMapper users = mock(UserMapper.class);
        AttachmentService attachments = mock(AttachmentService.class);
        MessageEntity first = message(topicId, 12L, "第二条");
        first.setAuthorUserId(actor);
        MessageEntity image = message(topicId, 11L, "");
        image.setMessageType("IMAGE");
        image.setContent("{\"attachmentId\":\"9\"}");
        MessageEntity last = message(topicId, 10L, "第一条");
        when(messages.selectList(any())).thenReturn(List.of(first, image, last));
        UserEntity user = new UserEntity();
        user.setId(actor);
        user.setDisplayName("小王");
        when(users.selectBatchIds(any())).thenReturn(List.of(user));
        when(attachments.messagePreviews(eq(projectId), any()))
                .thenReturn(
                        Map.of(
                                "9",
                                new AttachmentService.MessageAttachmentPreview(
                                        qg.qgent.attachment.service.AttachmentKind.IMAGE)));
        MessageViews views =
                new MessageViews(users, mock(AgentMapper.class), attachments, new ObjectMapper());
        MessageService service =
                new MessageService(
                        messages,
                        mock(TopicMapper.class),
                        mock(DirectConversationMapper.class),
                        users,
                        groupService,
                        new ObjectMapper(),
                        mock(EventService.class),
                        mock(NotificationService.class),
                        views,
                        mock(ApplicationEventPublisher.class));

        var page = service.list(actor, projectId, topicId, null, 2);

        assertThat(page.getData())
                .extracting(MessageResponse::getSequence)
                .containsExactly(12L, 11L);
        assertThat(page.getPage().isHasMore()).isTrue();
        assertThat(page.getData().getFirst().getSenderName()).isEqualTo("小王");
        assertThat(page.getData().get(1).getContent())
                .containsEntry("previewable", true)
                .containsEntry("previewType", "IMAGE");
        verify(attachments).messagePreviews(projectId, java.util.Set.of("9"));
        // 游标绑定群：同一群可续页，换一个群按无效游标拒绝
        service.list(actor, projectId, topicId, page.getPage().getNextCursor(), 2);
        assertThatThrownBy(() ->
                        service.list(
                                actor,
                                projectId,
                                TestIds.next(),
                                page.getPage().getNextCursor(),
                                2))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("INVALID_CURSOR"));
        assertThatThrownBy(() -> service.list(actor, projectId, topicId, null, 0))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("INVALID_PAGE_LIMIT"));
    }

    @Test
    void agentMessageWithMentionsValidatesAgentsPublishesEventAndNotifiesUsersAsAgent() {
        Long projectId = TestIds.next(),
                topicId = TestIds.next(),
                initiatingUserId = TestIds.next(),
                senderAgentId = TestIds.next(),
                targetAgentId = TestIds.next();
        TopicEntity topic = new TopicEntity();
        topic.setId(topicId);
        topic.setProjectId(projectId);
        topic.setName("登录联调");
        topic.setCreatedBy(initiatingUserId);
        TopicMapper groupMapper = mock(TopicMapper.class);
        when(groupMapper.selectOne(any())).thenReturn(topic);
        MessageMapper messages = mock(MessageMapper.class);
        when(messages.nextSequence(topicId)).thenReturn(5L, 6L);
        doAnswer(invocation -> {
                    MessageEntity entity = invocation.getArgument(0);
                    entity.setId(TestIds.next());
                    return 1;
                })
                .when(messages)
                .insert(any(MessageEntity.class));
        TopicService groupService = mock(TopicService.class);
        UserMapper users = mock(UserMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);
        qg.qgent.agent.entity.AgentEntity backend = new qg.qgent.agent.entity.AgentEntity();
        backend.setId(senderAgentId);
        backend.setName("后端 Agent");
        when(agentMapper.selectBatchIds(any())).thenReturn(List.of(backend));
        when(agentMapper.selectById(senderAgentId)).thenReturn(backend);
        NotificationService notifications = mock(NotificationService.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        MessageViews views =
                new MessageViews(users, agentMapper, mock(AttachmentService.class), new ObjectMapper());
        MessageService service =
                new MessageService(
                        messages,
                        groupMapper,
                        mock(DirectConversationMapper.class),
                        users,
                        groupService,
                        new ObjectMapper(),
                        mock(EventService.class),
                        notifications,
                        views,
                        publisher);

        Mention userMention = new Mention();
        userMention.setType("USER");
        userMention.setId(initiatingUserId);
        Mention agentMention = new Mention();
        agentMention.setType("AGENT");
        agentMention.setId(targetAgentId);
        MessageSendRequest withMentions = new MessageSendRequest();
        withMentions.setType("TEXT");
        withMentions.setContent(Map.of("text", "接口已就绪，请联调"));
        withMentions.setMentions(List.of(userMention, agentMention));

        MessageResponse sent =
                service.sendAsAgent(senderAgentId, topicId, initiatingUserId, withMentions);

        assertThat(sent.getSenderType()).isEqualTo("AGENT");
        assertThat(sent.getSenderId()).isEqualTo(senderAgentId.toString());
        verify(groupService).requireActiveTopicAgent(projectId, topicId, targetAgentId);
        MessageSentEvent expectedEvent =
                new MessageSentEvent(
                        initiatingUserId,
                        projectId,
                        topicId,
                        Long.valueOf(sent.getId()),
                        5L,
                        "AGENT",
                        senderAgentId,
                        List.of(userMention, agentMention));
        verify(publisher).publishEvent(expectedEvent);

        service.notifyMentionedUsersAfterCommit(expectedEvent, "登录联调", "接口已就绪，请联调");
        verify(notifications)
                .notify(
                        initiatingUserId,
                        projectId,
                        topicId,
                        "MESSAGE_MENTION",
                        "有人在Topic中提到了你",
                        "后端 Agent 在 Topic「登录联调」中提到了你：接口已就绪，请联调",
                        sent.getId());
        verify(users, never()).selectById(senderAgentId);

        // 无提及的 Agent 主动发言不发布提及事件
        MessageSendRequest plain = new MessageSendRequest();
        plain.setType("TEXT");
        plain.setContent(Map.of("text", "普通同步"));
        service.sendAsAgent(senderAgentId, topicId, initiatingUserId, plain);
        verifyNoMoreInteractions(publisher);
    }

    private MessageEntity message(Long topicId, long sequence, String text) {
        MessageEntity entity = new MessageEntity();
        entity.setId(TestIds.next());
        entity.setTopicId(topicId);
        entity.setSequenceNo(sequence);
        entity.setMessageType("TEXT");
        entity.setContent("{\"text\":\"" + text + "\"}");
        entity.setMentions("[]");
        entity.setCreatedAt(LocalDateTime.now());
        return entity;
    }
}
