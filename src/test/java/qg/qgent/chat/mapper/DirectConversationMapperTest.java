package qg.qgent.chat.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import qg.qgent.chat.entity.DirectConversationEntity;
import qg.qgent.support.IsolatedMysql;

class DirectConversationMapperTest {

    @Test
    void listsOnlyUsersOwnProjectConversationsAndMatchesAgentPeerStrictly() throws Exception {
        try (var db = new IsolatedMysql(DirectConversationMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'a@example.org','A','unused'),
                             (2,'b@example.org','B','unused'),
                             (3,'c@example.org','C','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'P1'),(2,1,'P2');
                    INSERT INTO topics(id,project_id,created_by,default_topic,kind,name)
                      VALUES (10,1,1,0,'DIRECT','dm-1-2'),
                             (11,1,2,0,'DIRECT','dm-2-3'),
                             (12,1,1,0,'DIRECT','dm-1-agent'),
                             (13,2,1,0,'DIRECT','dm-other-project');
                    """);
            }
            DirectConversationMapper mapper = db.mapper(DirectConversationMapper.class);
            insert(mapper, 10L, 1L, "USER", 1L, "USER", 2L);
            insert(mapper, 11L, 1L, "USER", 2L, "USER", 3L);
            insert(mapper, 12L, 1L, "USER", 1L, "AGENT", 50L);
            insert(mapper, 13L, 2L, "USER", 1L, "USER", 2L);

            assertThat(mapper.listForUser(1L, 1L))
                .extracting(DirectConversationEntity::getTopicId)
                .containsExactlyInAnyOrder(10L, 12L);
            assertThat(mapper.listForUser(1L, 2L))
                .extracting(DirectConversationEntity::getTopicId)
                .containsExactlyInAnyOrder(10L, 11L);
            assertThat(mapper.listForUser(2L, 1L))
                .extracting(DirectConversationEntity::getTopicId)
                .containsExactly(13L);

            assertThat(mapper.countAgentPeer(12L, 50L)).isEqualTo(1);
            assertThat(mapper.countAgentPeer(12L, 51L)).isZero();
            assertThat(mapper.countAgentPeer(10L, 2L)).isZero();
        }
    }

    private static void insert(
        DirectConversationMapper mapper,
        Long topicId,
        Long projectId,
        String aType,
        Long aId,
        String bType,
        Long bId) {
        DirectConversationEntity entity = new DirectConversationEntity();
        entity.setTopicId(topicId);
        entity.setProjectId(projectId);
        entity.setParticipantAType(aType);
        entity.setParticipantAId(aId);
        entity.setParticipantBType(bType);
        entity.setParticipantBId(bId);
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.insert(entity);
    }
}
