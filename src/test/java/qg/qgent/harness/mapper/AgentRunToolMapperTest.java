package qg.qgent.harness.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.support.MapperTestSupport;
import qg.qgent.support.TestIds;

class AgentRunToolMapperTest {
    @Test
    void settlesAToolByRunAndCallId() {
        var configuration = MapperTestSupport.configuration(AgentRunToolMapper.class);
        var sql =
                configuration
                        .getMappedStatement(AgentRunToolMapper.class.getName() + ".finish")
                        .getBoundSql(
                                Map.of(
                                        "runId",
                                        TestIds.next(),
                                        "toolCallId",
                                        "call-1",
                                        "state",
                                        "failed",
                                        "errorCode",
                                        "EDIT_CONFLICT",
                                        "output",
                                        "{\"ok\":false,\"errorCode\":\"EDIT_CONFLICT\"}",
                                        "finishedAt",
                                        LocalDateTime.now()))
                        .getSql();
        assertThat(sql)
                .contains("SET state = ?, error_code = ?, output = ?, finished_at = ?")
                .contains("WHERE run_id = ? AND tool_call_id = ? AND state = 'running'");
    }

    @Test
    void loadsAllToolsOfSeveralRunsInOneQuery() {
        var configuration = MapperTestSupport.configuration(AgentRunToolMapper.class);
        var sql =
                configuration
                        .getMappedStatement(AgentRunToolMapper.class.getName() + ".byRunIds")
                        .getBoundSql(Map.of("runIds", List.of(TestIds.next(), TestIds.next())))
                        .getSql();
        assertThat(sql)
                .contains("FROM agent_run_tools")
                .contains("WHERE run_id IN")
                .contains("ORDER BY id");
    }

    @Test
    void cancelsOnlyStillRunningToolsOfOneRun() {
        var configuration = MapperTestSupport.configuration(AgentRunToolMapper.class);
        var sql =
                configuration
                        .getMappedStatement(
                                AgentRunToolMapper.class.getName() + ".cancelRunningByRunId")
                        .getBoundSql(
                                Map.of("runId", TestIds.next(), "finishedAt", LocalDateTime.now()))
                        .getSql();
        assertThat(sql)
                .contains("SET state = 'cancelled', finished_at = ?")
                .contains("WHERE run_id = ? AND state = 'running'");
    }

    @Test
    void marksInterruptedRunningToolsWithoutFabricatingFinishTime() {
        var configuration = MapperTestSupport.configuration(AgentRunToolMapper.class);
        var sql =
                configuration
                        .getMappedStatement(
                                AgentRunToolMapper.class.getName() + ".markInterruptedRunning")
                        .getBoundSql(Map.of())
                        .getSql();
        assertThat(sql)
                .contains("SET state = 'interrupted'")
                .contains("WHERE state = 'running'")
                .doesNotContain("finished_at");
    }
}
