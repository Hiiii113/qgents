package qg.qgent.chat.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.view.TopicMemberCountRow;
import qg.qgent.support.IsolatedMysql;

class TopicMapperTest {

    @Test
    void listsVisibleTopicsCountsMembersScansTopicsAndPagesMessages() throws Exception {
        try (var db = new IsolatedMysql(TopicMapper.class, MessageMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'a@example.org','A','unused'),(2,'b@example.org','B','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'P1'),(2,1,'P2');
                    INSERT INTO project_members(project_id,user_id,role)
                      VALUES (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER');
                    INSERT INTO agents(id,project_id,name,default_agent,status)
                      VALUES (10,1,'Default',1,'ACTIVE');
                    INSERT INTO topics(id,project_id,created_by,default_topic,kind,name,created_at)
                      VALUES (100,1,1,1,'TOPIC','默认','2026-01-02 00:00:00'),
                             (101,1,1,0,'TOPIC','受邀','2026-01-01 00:00:00'),
                             (102,1,2,0,'TOPIC','未受邀','2026-01-01 00:00:00'),
                             (103,1,1,0,'DIRECT','私聊','2026-01-01 00:00:00'),
                             (200,2,1,1,'TOPIC','别项目','2026-01-01 00:00:00');
                    INSERT INTO topic_users(topic_id,user_id) VALUES (101,1),(102,2),(103,1);
                    INSERT INTO topic_agents(topic_id,agent_id) VALUES (100,10),(101,10);
                    INSERT INTO messages(id,topic_id,sequence_no,sender_type,author_user_id,client_message_id,message_type,content)
                      VALUES (1,100,1,'USER',1,'c-1','TEXT','{"text":"one"}'),
                             (2,100,2,'USER',1,'c-2','TEXT','{"text":"two"}'),
                             (3,100,3,'USER',1,NULL,'TEXT','{"text":"three"}');
                    """);
            }
            TopicMapper topics = db.mapper(TopicMapper.class);
            MessageMapper messages = db.mapper(MessageMapper.class);

            assertThat(topics.listVisibleByProject(1L, 1L))
                .extracting(TopicEntity::getId, TopicEntity::getName)
                .containsExactly(tuple(100L, "默认"), tuple(101L, "受邀"));
            assertThat(topics.selectVisibleUserIds(101L)).containsExactly(1L);
            assertThat(topics.countMembersByTopicIds(List.of(100L, 101L)))
                .extracting(TopicMemberCountRow::getTopicId, TopicMemberCountRow::getMemberCount)
                .containsExactlyInAnyOrder(tuple(100L, 3L), tuple(101L, 2L));

            // 行锁查询与 last_message_at 更新。
            assertThat(topics.selectByIdForUpdate(100L).getName()).isEqualTo("默认");
            LocalDateTime touchedAt = LocalDateTime.of(2026, 4, 2, 8, 30, 0);
            assertThat(topics.updateLastMessageAt(100L, touchedAt)).isEqualTo(1);
            assertThat(topics.selectById(100L).getLastMessageAt()).isEqualTo(touchedAt);

            // 后台记忆扫描按 ID 翻页且排除私聊。
            assertThat(topics.selectTopicsForMemoryScan(null, 2))
                .extracting(TopicEntity::getId)
                .containsExactly(100L, 101L);
            assertThat(topics.selectTopicsForMemoryScan(101L, 10))
                .extracting(TopicEntity::getId)
                .containsExactly(102L, 200L);

            // clientMessageId 幂等查找与游标向前翻页。
            assertThat(messages.selectByClientMessageId(100L, "c-2").getId()).isEqualTo(2L);
            assertThat(messages.selectByClientMessageId(100L, "missing")).isNull();
            assertThat(messages.selectPageBeforeSequence(100L, null, 2))
                .extracting(MessageEntity::getSequenceNo)
                .containsExactly(3L, 2L);
            assertThat(messages.selectPageBeforeSequence(100L, 2L, 2))
                .extracting(MessageEntity::getSequenceNo)
                .containsExactly(1L);
        }
    }
}
