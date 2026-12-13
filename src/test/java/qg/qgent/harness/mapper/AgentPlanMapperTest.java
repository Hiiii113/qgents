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
    void selectsPlanByTopicAndAgentAndByProjectAndTopic() {
        var configuration = MapperTestSupport.configuration(AgentPlanMapper.class);
        var singleSql =
            configuration
                .getMappedStatement(AgentPlanMapper.class.getName() + ".selectByTopicAndAgent")
                .getBoundSql(Map.of("topicId", TestIds.next(), "agentId", TestIds.next()))
                .getSql();
        var listSql =
            configuration
                .getMappedStatement(AgentPlanMapper.class.getName() + ".selectByProjectAndTopic")
                .getBoundSql(Map.of("projectId", TestIds.next(), "topicId", TestIds.next()))
                .getSql();
        assertThat(singleSql).contains("FROM agent_plans").contains("WHERE topic_id = ? AND agent_id = ?");
        assertThat(listSql)
            .contains("FROM agent_plans")
            .contains("WHERE project_id = ? AND topic_id = ?")
            .contains("ORDER BY updated_at DESC");
    }
}
