package qg.qgent.chat.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.view.TopicLatestSequenceRow;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.team.entity.TeamEntity;
import qg.qgent.team.mapper.TeamMapper;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

class MessageLatestSequenceMysqlIntegrationTest {
    private static IsolatedMysql database;

    @BeforeAll
    static void openDatabase() throws Exception {
        database =
                new IsolatedMysql(
                        UserMapper.class,
                        TeamMapper.class,
                        ProjectMapper.class,
                        TopicMapper.class,
                        MessageMapper.class);
    }

    @AfterAll
    static void closeDatabase() throws Exception {
        if (database != null) database.close();
    }

    @Test
    void returnsMaximumSequenceForTopicsWithMessagesAndOmitsEmptyTopics() {
        UserMapper users = database.mapper(UserMapper.class);
        TeamMapper teams = database.mapper(TeamMapper.class);
        ProjectMapper projects = database.mapper(ProjectMapper.class);
        TopicMapper topics = database.mapper(TopicMapper.class);
        MessageMapper messages = database.mapper(MessageMapper.class);

        UserEntity owner = new UserEntity();
        owner.setEmail("owner@example.org");
        owner.setDisplayName("Owner");
        owner.setPasswordHash("unused");
        users.insert(owner);

        TeamEntity team = new TeamEntity();
        team.setOwnerUserId(owner.getId());
        team.setName("Team");
        teams.insert(team);

        ProjectEntity project = new ProjectEntity();
        project.setTeamId(team.getId());
        project.setCreatedBy(owner.getId());
        project.setName("Project");
        projects.insert(project);

        TopicEntity first = topic(topics, project.getId(), owner.getId(), "First");
        TopicEntity second = topic(topics, project.getId(), owner.getId(), "Second");
        TopicEntity empty = topic(topics, project.getId(), owner.getId(), "Empty");
        message(messages, first.getId(), 1L, owner.getId());
        message(messages, first.getId(), 5L, owner.getId());
        message(messages, second.getId(), 2L, owner.getId());

        List<TopicLatestSequenceRow> rows =
                messages.selectLatestSequencesByTopicIds(
                        List.of(first.getId(), second.getId(), empty.getId()));

        assertThat(rows)
                .extracting(
                        TopicLatestSequenceRow::getTopicId,
                        TopicLatestSequenceRow::getLatestSequence)
                .containsExactlyInAnyOrder(tuple(first.getId(), 5L), tuple(second.getId(), 2L));
    }

    private static TopicEntity topic(
            TopicMapper mapper, Long projectId, Long createdBy, String name) {
        TopicEntity topic = new TopicEntity();
        topic.setProjectId(projectId);
        topic.setCreatedBy(createdBy);
        topic.setDefaultTopic(false);
        topic.setKind(TopicEntity.KIND_TOPIC);
        topic.setName(name);
        mapper.insert(topic);
        return topic;
    }

    private static void message(
            MessageMapper mapper, Long topicId, long sequenceNo, Long authorUserId) {
        MessageEntity message = new MessageEntity();
        message.setTopicId(topicId);
        message.setSequenceNo(sequenceNo);
        message.setAuthorUserId(authorUserId);
        message.setSenderType("USER");
        message.setMessageType("TEXT");
        message.setContent("{\"text\":\"message\"}");
        mapper.insert(message);
    }
}
