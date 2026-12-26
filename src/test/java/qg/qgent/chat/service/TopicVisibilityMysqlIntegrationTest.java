package qg.qgent.chat.service;

import org.junit.jupiter.api.Test;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.TopicResponse;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicAgentMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.mapper.TopicReadStateMapper;
import qg.qgent.chat.mapper.TopicUserMapper;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserTopicPreferenceMapper;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;

class TopicVisibilityMysqlIntegrationTest {
    @Test
    void listFiltersByProjectAndMembershipWithConstantSelectCount() throws Exception {
        try (var db = new IsolatedMysql(TopicMapper.class, TopicUserMapper.class, TopicAgentMapper.class,
            MessageMapper.class, TopicReadStateMapper.class, UserTopicPreferenceMapper.class,
            ProjectMapper.class, ProjectMemberMapper.class)) {
            seed(db);
            var members = db.mapper(ProjectMemberMapper.class);
            var messages = db.mapper(MessageMapper.class);
            var service = new TopicService(db.mapper(TopicMapper.class), members,
                db.mapper(TopicUserMapper.class), messages,
                new ConversationState(messages, db.mapper(TopicReadStateMapper.class)),
                db.mapper(UserTopicPreferenceMapper.class),
                new ProjectAccessService(db.mapper(ProjectMapper.class), members),
                mock(EventService.class), db.mapper(TopicAgentMapper.class), mock(AgentService.class));

            long beforeSmallList = db.sessionSelectCount();
            var smallList = service.list(1L, 1L);
            long selectsForSmallList = db.sessionSelectCount() - beforeSmallList;

            long beforeLargeList = db.sessionSelectCount();
            var largeList = service.list(1L, 2L);
            long selectsForLargeList = db.sessionSelectCount() - beforeLargeList;

            assertThat(smallList).extracting(TopicResponse::getId, TopicResponse::getMemberCount)
                .containsExactly(tuple("11", 3L), tuple("12", 2L));
            assertThat(largeList).hasSize(21);
            assertThat(largeList.getFirst().getId()).isEqualTo("21");
            assertThat(largeList.subList(1, 21)).allSatisfy(topic -> {
                assertThat(topic.getTitle()).startsWith("Invited ");
                assertThat(topic.getMemberCount()).isEqualTo(1L);
            });
            assertThat(selectsForSmallList).isPositive();
            assertThat(selectsForLargeList).isEqualTo(selectsForSmallList);
        }
    }

    private void seed(IsolatedMysql db) throws SQLException {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash)
                  VALUES (1,'a@example.org','A','unused'),(2,'b@example.org','B','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Small'),(2,1,'Large');
                INSERT INTO project_members(project_id,user_id,role)
                  VALUES (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER'),(2,1,'PROJECT_ADMIN'),(2,2,'PROJECT_MEMBER');
                INSERT INTO topics(id,project_id,created_by,name,default_topic,kind,created_at)
                  VALUES (11,1,1,'Default',1,'TOPIC','2026-01-02 00:00:00'),
                         (12,1,2,'Invited',0,'TOPIC','2026-01-01 00:00:00'),
                         (13,1,2,'Hidden',0,'TOPIC','2026-01-01 00:00:00'),
                         (14,1,1,'Direct',0,'DIRECT','2026-01-01 00:00:00'),
                         (21,2,1,'Default',1,'TOPIC','2026-01-02 00:00:00');
                INSERT INTO topic_users(topic_id,user_id) VALUES (12,1),(13,2),(14,1);
                INSERT INTO agents(id,project_id,name) VALUES (1,1,'Agent');
                INSERT INTO topic_agents(topic_id,agent_id) VALUES (11,1),(12,1);
                """);
            try (var topic = connection.prepareStatement(
                     "INSERT INTO topics(id,project_id,created_by,name) VALUES (?,2,1,?)");
                 var member = connection.prepareStatement(
                     "INSERT INTO topic_users(topic_id,user_id) VALUES (?,?)")) {
                for (int i = 100; i < 140; i++) {
                    boolean visible = i < 120;
                    topic.setInt(1, i);
                    topic.setString(2, (visible ? "Invited " : "Hidden ") + i);
                    topic.executeUpdate();
                    member.setInt(1, i);
                    member.setInt(2, visible ? 1 : 2);
                    member.executeUpdate();
                }
            }
        }
    }
}
