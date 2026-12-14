package qg.qgent.harness.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.support.MapperTestSupport;
import qg.qgent.support.TestIds;

class AgentRunMapperTest {

    @Test
    void selectsRecentRootsWithOptionalActiveOnlyFilter() {
        var configuration = MapperTestSupport.configuration(AgentRunMapper.class);
        var allSql =
            configuration
                .getMappedStatement(AgentRunMapper.class.getName() + ".selectRecentRoots")
                .getBoundSql(
                    Map.of(
                        "projectId", TestIds.next(),
                        "topicId", TestIds.next(),
                        "activeOnly", false,
                        "limit", 20))
                .getSql();
        var activeSql =
            configuration
                .getMappedStatement(AgentRunMapper.class.getName() + ".selectRecentRoots")
                .getBoundSql(
                    Map.of(
                        "projectId", TestIds.next(),
                        "topicId", TestIds.next(),
                        "activeOnly", true,
                        "limit", 20))
                .getSql();
        assertThat(allSql)
            .contains("FROM agent_runs")
            .contains("parent_run_id IS NULL")
            .doesNotContain("RUNNING");
        assertThat(activeSql)
            .contains("parent_run_id IS NULL")
            .contains("status IN ('RUNNING', 'CANCELLING')");
    }

    @Test
    void selectsChildrenByParentRunIdsInOrder() throws Exception {
        try (var db = new qg.qgent.support.IsolatedMysql(AgentRunMapper.class)) {
            var mapper = db.mapper(AgentRunMapper.class);
            for (long id : List.of(3L, 2L, 1L)) {
                var run = new qg.qgent.harness.entity.AgentRunEntity();
                run.setId(id);
                run.setParentRunId(id + 10);
                run.setProjectId(1L);
                run.setTopicId(1L);
                run.setAgentId(1L);
                run.setCreatedBy(1L);
                run.setInstruction("test");
                run.setStatus(qg.qgent.harness.entity.RunStatus.RUNNING);
                mapper.insert(run);
            }
            assertThat(mapper.selectChildrenByParentIds(List.of(13L, 11L)))
                .extracting("id").containsExactly(1L, 3L);
        }
    }
}
