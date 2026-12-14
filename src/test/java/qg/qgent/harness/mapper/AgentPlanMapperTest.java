package qg.qgent.harness.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.support.MapperTestSupport;
import qg.qgent.support.TestIds;

class AgentPlanMapperTest {

    @Test
    void upsertsPlanByTopicAndAgentWithMonotonicRevision() {
        var configuration = MapperTestSupport.configuration(AgentPlanMapper.class);
        var sql =
            configuration
                .getMappedStatement(AgentPlanMapper.class.getName() + ".upsert")
                .getBoundSql(
                    Map.of(
                        "projectId", TestIds.next(),
                        "topicId", TestIds.next(),
                        "agentId", TestIds.next(),
                        "stepsJson", "[]",
                        "updatedAt", LocalDateTime.now()))
                .getSql();
        assertThat(sql)
            .contains("INSERT INTO agent_plans")
            .contains("ON DUPLICATE KEY UPDATE")
            .contains("revision = revision + 1");
    }

    @Test
    void selectsPlanByTopicAndAgentAndByProjectAndTopic() throws Exception {
        try (var db = new qg.qgent.support.IsolatedMysql(AgentPlanMapper.class)) {
            db.seedPlanMembers();
            var mapper = db.mapper(AgentPlanMapper.class);
            var now = LocalDateTime.now();
            mapper.upsert(1L, 1L, 1L, "[]", now);
            mapper.upsert(1L, 1L, 2L, "[]", now.plusSeconds(1));
            mapper.upsert(1L, 2L, 1L, "[]", now.plusSeconds(2));
            assertThat(mapper.selectByTopicAndAgent(1L, 1L).getTopicId()).isEqualTo(1L);
            assertThat(mapper.selectByProjectAndTopic(1L, 1L))
                .extracting("agentId").containsExactly(2L, 1L);
            assertThat(mapper.selectByProjectAndTopic(2L, 1L)).isEmpty();
        }
    }
}
