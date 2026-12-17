package qg.qgent.team.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.attachment.mapper.AttachmentMapper;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.chat.entity.DirectConversationEntity;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.TopicReadStateMapper;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.notification.mapper.NotificationMapper;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.team.entity.TeamEntity;
import qg.qgent.team.mapper.TeamMapper;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;
import qg.qgent.workspace.mapper.WorkspaceMapper;

class TeamDisbandMysqlIntegrationTest {
    private static IsolatedMysql database;

    @BeforeAll
    static void openDatabase() throws Exception {
        database =
                new IsolatedMysql(
                        UserMapper.class,
                        TeamMapper.class,
                        ProjectMapper.class,
                        NotificationMapper.class,
                        TopicMapper.class,
                        DirectConversationMapper.class,
                        MessageMapper.class,
                        TopicReadStateMapper.class,
                        UserTopicPreferenceMapper.class,
                        AgentRunMapper.class,
                        AgentMapper.class,
                        WorkspaceMapper.class,
                        SkillMapper.class,
                        AttachmentMapper.class);
    }

    @AfterAll
    static void closeDatabase() throws Exception {
        if (database != null) database.close();
    }

    @Test
    void disbandDeletesReadStatesAndPreferencesBeforeTopics() throws Exception {
        UserMapper users = database.mapper(UserMapper.class);
        TeamMapper teams = database.mapper(TeamMapper.class);
        ProjectMapper projects = database.mapper(ProjectMapper.class);
        TopicMapper topics = database.mapper(TopicMapper.class);
        DirectConversationMapper directConversations =
                database.mapper(DirectConversationMapper.class);
        MessageMapper messages = database.mapper(MessageMapper.class);
        TopicReadStateMapper readStates = database.mapper(TopicReadStateMapper.class);
        UserTopicPreferenceMapper preferences =
                database.mapper(UserTopicPreferenceMapper.class);

        UserEntity owner = user(users, "owner@example.org", "Owner");
        UserEntity member = user(users, "member@example.org", "Member");

        TeamEntity team = new TeamEntity();
        team.setOwnerUserId(owner.getId());
        team.setName("Team");
        teams.insert(team);

        ProjectEntity project = new ProjectEntity();
        project.setTeamId(team.getId());
        project.setCreatedBy(owner.getId());
        project.setName("Project");
        projects.insert(project);

        TopicEntity general =
                topic(
                        topics,
                        project.getId(),
                        owner.getId(),
                        true,
                        TopicEntity.KIND_TOPIC,
                        "General");
        TopicEntity direct =
                topic(
                        topics,
                        project.getId(),
                        owner.getId(),
                        false,
                        TopicEntity.KIND_DIRECT,
                        "Direct");

        DirectConversationEntity conversation = new DirectConversationEntity();
        conversation.setTopicId(direct.getId());
        conversation.setProjectId(project.getId());
        conversation.setParticipantAType(DirectConversationEntity.TYPE_USER);
        conversation.setParticipantAId(owner.getId());
        conversation.setParticipantBType(DirectConversationEntity.TYPE_USER);
        conversation.setParticipantBId(member.getId());
        directConversations.insert(conversation);

        MessageEntity root = message(messages, general.getId(), 1L, member.getId(), "root", null);
        message(messages, general.getId(), 2L, owner.getId(), "reply", root.getId());
        message(messages, direct.getId(), 1L, owner.getId(), "direct", null);

        readStates.upsertSequence(owner.getId(), general.getId(), 1L);
        readStates.upsertSequence(member.getId(), direct.getId(), 1L);
        assertThat(messages.countUnreadByTopicIds(List.of(general.getId()), owner.getId()))
                .isEmpty();
        assertThat(messages.countUnreadByTopicIds(List.of(direct.getId()), member.getId()))
                .isEmpty();

        preferences.upsertPin(owner.getId(), general.getId(), true);
        preferences.upsertPin(owner.getId(), direct.getId(), true);
        assertThat(countRows("topic_read_state")).isEqualTo(2);
        assertThat(countRows("user_topic_preference")).isEqualTo(2);
        assertThat(
                        preferences.selectPinnedTopicIds(
                                owner.getId(), List.of(general.getId(), direct.getId())))
                .containsExactlyInAnyOrder(general.getId(), direct.getId());

        Path projectDataRoot = Path.of("target", "team-disband-mysql-unused");

        TeamDisbandService service =
                new TeamDisbandService(
                        projects,
                        database.mapper(NotificationMapper.class),
                        topics,
                        messages,
                        readStates,
                        preferences,
                        database.mapper(AgentRunMapper.class),
                        database.mapper(AgentMapper.class),
                        database.mapper(WorkspaceMapper.class),
                        database.mapper(SkillMapper.class),
                        database.mapper(AttachmentMapper.class),
                        teams,
                        new ProjectDirectoryService(
                                projectDataRoot.toString(), projectDataRoot.toString()),
                        mock(SandboxService.class),
                        mock(SandboxSessionManager.class),
                        mock(AvatarStorageService.class));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.deleteTeam(team.getId(), null);
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertThat(teams.selectById(team.getId())).isNull();
        assertThat(projects.selectById(project.getId())).isNull();
        assertThat(topics.selectById(general.getId())).isNull();
        assertThat(topics.selectById(direct.getId())).isNull();
        assertThat(directConversations.selectById(direct.getId())).isNull();
        assertThat(messages.selectCount(null)).isZero();
        assertThat(countRows("topic_read_state")).isZero();
        assertThat(countRows("user_topic_preference")).isZero();
        assertThat(
                        preferences.selectPinnedTopicIds(
                                owner.getId(), List.of(general.getId(), direct.getId())))
                .isEmpty();
    }

    private static long countRows(String table) throws Exception {
        try (var connection = database.openConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertThat(resultSet.next()).isTrue();
            return resultSet.getLong(1);
        }
    }

    private static UserEntity user(UserMapper mapper, String email, String displayName) {
        UserEntity user = new UserEntity();
        user.setEmail(email);
        user.setDisplayName(displayName);
        user.setPasswordHash("unused");
        mapper.insert(user);
        return user;
    }

    private static TopicEntity topic(
            TopicMapper mapper,
            Long projectId,
            Long createdBy,
            boolean defaultTopic,
            String kind,
            String name) {
        TopicEntity topic = new TopicEntity();
        topic.setProjectId(projectId);
        topic.setCreatedBy(createdBy);
        topic.setDefaultTopic(defaultTopic);
        topic.setKind(kind);
        topic.setName(name);
        mapper.insert(topic);
        return topic;
    }

    private static MessageEntity message(
            MessageMapper mapper,
            Long topicId,
            long sequenceNo,
            Long authorUserId,
            String text,
            Long replyToMessageId) {
        MessageEntity message = new MessageEntity();
        message.setTopicId(topicId);
        message.setSequenceNo(sequenceNo);
        message.setAuthorUserId(authorUserId);
        message.setSenderType("USER");
        message.setMessageType("TEXT");
        message.setContent("{\"text\":\"" + text + "\"}");
        message.setReplyToMessageId(replyToMessageId);
        mapper.insert(message);
        return message;
    }
}
