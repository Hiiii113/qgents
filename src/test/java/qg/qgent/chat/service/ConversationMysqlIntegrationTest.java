package qg.qgent.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.chat.dto.DirectConversationCreateRequest;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.*;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentPlanMapper;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.dto.ProjectMemberUpdateRequest;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.service.ProjectService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;
import qg.qgent.workspace.mapper.WorkspaceMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationMysqlIntegrationTest {
    private static final long PROJECT = 1L, ADMIN = 1L, INVITED = 2L, UNINVITED = 3L, OUTSIDER = 4L;
    private static final long DEFAULT_TOPIC = 10L, TOPIC = 11L, AGENT = 1L, APPLICATION = 2L;

    private IsolatedMysql db;
    private TransactionTemplate tx;
    private TopicMapper topicRows;
    private TopicMapper transactionalTopics;
    private ProjectMapper transactionalProjects;
    private ProjectMapper projectRows;
    private ProjectMemberMapper memberRows;
    private MessageMapper messageRows;
    private ProjectService projects;
    private MessageService messages;
    private AgentApplicationService applications;
    private DirectMessageService direct;
    private AgentPlanService plans;
    private AgentRunService runs;
    private AgentStreamService streams;
    private RealtimeHub hub;
    private final NotificationService notifications = mock(NotificationService.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);

    @BeforeEach
    void setUp() throws Exception {
        db = new IsolatedMysql();
        seed();
        tx = db.transactions();
        var session = db.transactionalSession(
            ProjectMapper.class, ProjectMemberMapper.class, TopicMapper.class, TopicUserMapper.class,
            TopicAgentMapper.class, DirectConversationMapper.class, MessageMapper.class, UserMapper.class,
            TopicReadStateMapper.class, AgentMapper.class, AgentPlanMapper.class, AgentRunMapper.class,
            AgentRunToolMapper.class);
        transactionalTopics = session.getMapper(TopicMapper.class);
        topicRows = mock(TopicMapper.class, delegatesTo(transactionalTopics));
        transactionalProjects = session.getMapper(ProjectMapper.class);
        projectRows = mock(ProjectMapper.class, delegatesTo(transactionalProjects));
        memberRows = session.getMapper(ProjectMemberMapper.class);
        messageRows = session.getMapper(MessageMapper.class);
        var topicUsers = session.getMapper(TopicUserMapper.class);
        var directRows = session.getMapper(DirectConversationMapper.class);
        var userRows = session.getMapper(UserMapper.class);
        var agentRows = session.getMapper(AgentMapper.class);
        var access = new ProjectAccessService(projectRows, memberRows);
        var agentService = mock(AgentService.class);
        applications = new AgentApplicationService(agentRows, access, projectRows, messageRows, 10);
        var json = new ObjectMapper().findAndRegisterModules();
        hub = new RealtimeHub(json);
        var events = new EventService(memberRows, topicRows, hub);
        var state = new ConversationState(messageRows, session.getMapper(TopicReadStateMapper.class));
        var topics = new TopicService(topicRows, memberRows, topicUsers, messageRows, state,
            mock(UserTopicPreferenceMapper.class), access, events, session.getMapper(TopicAgentMapper.class),
            agentService);
        var views = new MessageViews(userRows, agentRows, mock(AttachmentService.class), json);
        messages = new MessageService(messageRows, topicRows, directRows, userRows, topics, json,
            events, notifications, views, publisher);
        direct = new DirectMessageService(directRows, topicRows, topicUsers, state, messages,
            access, memberRows, projectRows, agentService, agentRows, userRows);
        projects = new ProjectService(projectRows, memberRows, userRows, access, publisher, notifications,
            events, mock(AvatarStorageService.class), agentService);
        plans = new AgentPlanService(session.getMapper(AgentPlanMapper.class), agentRows, topics,
            directRows, hub, json);
        var runRows = session.getMapper(AgentRunMapper.class);
        var toolRows = session.getMapper(AgentRunToolMapper.class);
        streams = new AgentStreamService(runRows, toolRows, topics, hub, agentRows,
            mock(WorkspaceMapper.class), access, plans);
        runs = new AgentRunService(runRows, toolRows, messages, topics, access, streams);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (db != null) db.close();
    }

    @Test
    void topicSendsAndClientRetriesSeeThePrecedingCommit() throws Exception {
        var secondLock = observeSecondTopicLock(TOPIC);
        var distinct = race(
            () -> messages.send(ADMIN, PROJECT, TOPIC, text("one")),
            () -> messages.send(INVITED, PROJECT, TOPIC, text("two")),
            secondLock);
        assertThat(distinct).extracting(m -> m.sequence()).containsExactly(1L, 2L);

        var retryLock = observeSecondTopicLock(TOPIC);
        var retries = race(
            () -> messages.send(ADMIN, PROJECT, TOPIC, text("retry")),
            () -> messages.send(ADMIN, PROJECT, TOPIC, text("retry")),
            retryLock);
        assertThat(retries.getFirst().id()).isEqualTo(retries.getLast().id());
        assertThat(messageRows.selectAfterSequence(TOPIC, 0L, 10)).hasSize(3);
    }

    @Test
    void simultaneousDirectOpensShareOneConversationAndSendsSeeThePrecedingCommit() throws Exception {
        var opened = race(() -> openDirect(ADMIN, INVITED), () -> openDirect(INVITED, ADMIN),
            observeSecondProjectLock());
        assertThat(opened).containsOnly(opened.getFirst());
        var id = opened.getFirst();

        var sent = race(() -> direct.send(ADMIN, PROJECT, id, text("one")),
            () -> direct.send(INVITED, PROJECT, id, text("two")), observeSecondTopicLock(id));
        assertThat(sent).extracting(m -> m.sequence()).containsExactly(1L, 2L);
    }

    @Test
    void onlyVisibleUsersCanBeMentionedAndDeliveryRechecksMembership() {
        assertThatThrownBy(() -> inTransaction(() -> messages.send(ADMIN, PROJECT, TOPIC, mention(UNINVITED))))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("USER_NOT_IN_TOPIC");
        assertThatThrownBy(() -> inTransaction(() -> messages.send(ADMIN, PROJECT, TOPIC, mention(OUTSIDER))))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("USER_NOT_IN_TOPIC");

        var sent = inTransaction(() -> messages.send(ADMIN, PROJECT, TOPIC, mention(INVITED)));
        var event = new MessageSentEvent(ADMIN, PROJECT, TOPIC, Long.valueOf(sent.id()),
            List.of(new Mention("USER", INVITED)));
        messages.notifyMentionedUsersAfterCommit(event, "Restricted", "hello");
        verify(notifications).notify(eq(INVITED), eq(PROJECT), eq(TOPIC),
            eq("MESSAGE_MENTION"), any(), any(), eq(sent.id()));

        inTransaction(() -> projects.removeMember(ADMIN, PROJECT, INVITED));
        messages.notifyMentionedUsersAfterCommit(event, "Restricted", "hello");
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void onlyTheAdminsOwnDefaultTopicMessageConfirmsAnApplicationDecision() {
        var command = new MessageSendRequest("TEXT",
            Map.of("text", "@Qgent /agent-application approve " + APPLICATION),
            List.of(new Mention("AGENT", AGENT)), null, null);
        var otherUser = inTransaction(() -> messages.send(INVITED, PROJECT, DEFAULT_TOPIC, command));
        var restricted = inTransaction(() -> messages.send(ADMIN, PROJECT, TOPIC, command));
        var fromAgent = inTransaction(() -> messages.sendAsAgent(AGENT, DEFAULT_TOPIC, ADMIN, command));
        for (var message : List.of(otherUser, restricted, fromAgent)) {
            assertThatThrownBy(() -> inTransaction(() ->
                applications.approve(ADMIN, PROJECT, APPLICATION, Long.valueOf(message.id()))))
                .isInstanceOf(ApiException.class).extracting("code")
                .isEqualTo("AGENT_APPLICATION_CONFIRMATION_REQUIRED");
        }

        var confirmation = inTransaction(() -> messages.send(ADMIN, PROJECT, DEFAULT_TOPIC, command));
        long confirmationId = Long.parseLong(confirmation.id());
        assertThatThrownBy(() -> inTransaction(() ->
            applications.reject(ADMIN, PROJECT, APPLICATION, confirmationId)))
            .isInstanceOf(ApiException.class).extracting("code")
            .isEqualTo("AGENT_APPLICATION_CONFIRMATION_REQUIRED");
        var approved = inTransaction(() -> applications.approve(ADMIN, PROJECT, APPLICATION, confirmationId));
        assertThat(approved.getStatus()).isEqualTo("ACTIVE");
        assertThat(approved.getApprovedBy()).isEqualTo(ADMIN);
    }

    @Test
    void removedMemberStopsReceivingConversationFramesOnOpenAndReconnectedSockets() throws Exception {
        long dm = inTransaction(() -> openDirect(ADMIN, INVITED));
        var remaining = socket(ADMIN);
        var removed = socket(INVITED);
        var run = runs.startRoot(AGENT, PROJECT, TOPIC, null, ADMIN, "task", "test-model");
        var sink = streams.sink(run);
        inTransaction(() -> messages.send(ADMIN, PROJECT, TOPIC, text("before")));
        inTransaction(() -> direct.send(ADMIN, PROJECT, dm, text("before")));
        verify(removed, atLeast(3)).sendMessage(any(TextMessage.class));
        clearInvocations(removed, remaining);

        inTransaction(() -> projects.removeMember(ADMIN, PROJECT, INVITED));
        var reconnected = socket(INVITED);
        inTransaction(() -> messages.send(ADMIN, PROJECT, TOPIC, text("after")));
        inTransaction(() -> direct.send(ADMIN, PROJECT, dm, text("after")));
        inTransaction(() -> plans.replacePlan(PROJECT, TOPIC, AGENT, List.of()));
        runs.finishRoot(run, RunStatus.SUCCEEDED, "done", 1);
        sink.finished();

        verify(remaining, times(4)).sendMessage(any(TextMessage.class));
        verify(removed, never()).sendMessage(any());
        verify(reconnected, never()).sendMessage(any());
    }

    @Test
    void lastAdminCannotDemoteOrRemoveThemselves() {
        var downgrade = new ProjectMemberUpdateRequest("PROJECT_MEMBER");
        assertThatThrownBy(() -> inTransaction(() -> projects.updateMember(ADMIN, PROJECT, ADMIN, downgrade)))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("LAST_PROJECT_ADMIN");
        assertThatThrownBy(() -> inTransaction(() -> projects.removeMember(ADMIN, PROJECT, ADMIN)))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("LAST_PROJECT_ADMIN");
        assertThat(memberRows.countAdmins(PROJECT)).isEqualTo(1);

        inTransaction(() -> projects.updateMember(ADMIN, PROJECT, INVITED,
            new ProjectMemberUpdateRequest("PROJECT_ADMIN")));
        assertThat(inTransaction(() -> projects.updateMember(ADMIN, PROJECT, ADMIN, downgrade)).role())
            .isEqualTo("PROJECT_MEMBER");
        assertThat(memberRows.countAdmins(PROJECT)).isEqualTo(1);
    }

    @Test
    void concurrentSelfRemovalsLeaveOneAdmin() throws Exception {
        inTransaction(() -> projects.updateMember(ADMIN, PROJECT, INVITED,
            new ProjectMemberUpdateRequest("PROJECT_ADMIN")));
        assertThatThrownBy(() -> race(() -> projects.removeMember(ADMIN, PROJECT, ADMIN),
            () -> projects.removeMember(INVITED, PROJECT, INVITED), observeSecondProjectLock()))
            .isInstanceOf(ExecutionException.class).cause()
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("LAST_PROJECT_ADMIN");
        assertThat(memberRows.countAdmins(PROJECT)).isEqualTo(1);
    }

    private long openDirect(long actor, long peer) {
        return Long.parseLong(direct.create(actor, PROJECT, new DirectConversationCreateRequest("USER", peer)).id());
    }

    private WebSocketSession socket(long user) {
        var socket = mock(WebSocketSession.class);
        when(socket.isOpen()).thenReturn(true);
        hub.register(user, socket);
        return socket;
    }

    private MessageSendRequest text(String clientId) {
        return new MessageSendRequest("TEXT", Map.of("text", "hello"), List.of(), null, clientId);
    }

    private MessageSendRequest mention(long user) {
        return new MessageSendRequest("TEXT", Map.of("text", "hello"),
            List.of(new Mention("USER", user)), null, null);
    }

    private <T> T inTransaction(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    private CountDownLatch observeSecondTopicLock(long topic) {
        var entered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) entered.countDown();
            return transactionalTopics.selectByIdForUpdate(topic);
        }).when(topicRows).selectByIdForUpdate(topic);
        return entered;
    }

    private CountDownLatch observeSecondProjectLock() {
        var entered = new CountDownLatch(1);
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) entered.countDown();
            return transactionalProjects.selectByIdForUpdate(PROJECT);
        }).when(projectRows).selectByIdForUpdate(PROJECT);
        return entered;
    }

    private <T> List<T> race(Supplier<T> first, Supplier<T> second, CountDownLatch secondAtLock) throws Exception {
        var beforeCommit = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstResult = workers.submit(() -> inTransaction(() -> {
                T result = first.get();
                beforeCommit.countDown();
                await(commit);
                return result;
            }));
            try {
                await(beforeCommit);
                var secondResult = workers.submit(() -> inTransaction(second));
                await(secondAtLock);
                commit.countDown();
                return List.of(firstResult.get(5, TimeUnit.SECONDS), secondResult.get(5, TimeUnit.SECONDS));
            } finally {
                commit.countDown();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private void seed() throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES
                  (1,'admin@example.org','Admin','unused'),(2,'invited@example.org','Invited','unused'),
                  (3,'uninvited@example.org','Uninvited','unused'),(4,'outside@example.org','Outside','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                INSERT INTO project_members(project_id,user_id,role) VALUES
                  (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER'),(1,3,'PROJECT_MEMBER');
                INSERT INTO topics(id,project_id,created_by,name,default_topic,kind)
                  VALUES (10,1,1,'Default',1,'TOPIC'),(11,1,1,'Restricted',0,'TOPIC');
                INSERT INTO topic_users(topic_id,user_id) VALUES (11,1),(11,2);
                INSERT INTO agents(id,project_id,name,status)
                  VALUES (1,1,'Qgent','ACTIVE'),(2,1,'Proposed Agent','PENDING');
                INSERT INTO topic_agents(topic_id,agent_id) VALUES (10,1),(11,1);
                """);
        }
    }
}
