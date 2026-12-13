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
    void selectsChildrenByParentRunIdsInOrder() {
        var configuration = MapperTestSupport.configuration(AgentRunMapper.class);
        var sql =
            configuration
                .getMappedStatement(AgentRunMapper.class.getName() + ".selectChildrenByParentIds")
                .getBoundSql(Map.of("parentRunIds", List.of(TestIds.next(), TestIds.next())))
                .getSql();
        assertThat(sql)
            .contains("FROM agent_runs")
            .contains("WHERE parent_run_id IN")
            .contains("ORDER BY id");
    }
}
