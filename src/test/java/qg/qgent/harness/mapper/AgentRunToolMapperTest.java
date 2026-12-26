package qg.qgent.harness.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.support.IsolatedMysql;

class AgentRunToolMapperTest {

    @Test
    void finishesCancelsAndInterruptsOnlyRunningToolsInOrder() throws Exception {
        try (var db = new IsolatedMysql(AgentRunMapper.class, AgentRunToolMapper.class)) {
            AgentRunMapper runMapper = db.mapper(AgentRunMapper.class);
            AgentRunToolMapper mapper = db.mapper(AgentRunToolMapper.class);
            Long runA = insertRun(runMapper);
            Long runB = insertRun(runMapper);

            LocalDateTime start = LocalDateTime.of(2026, 4, 1, 12, 0, 0);
            insertTool(mapper, runA, "call-1", "read_file", 1, start);
            insertTool(mapper, runA, "call-2", "edit_file", 1, start.plusSeconds(1));
            insertTool(mapper, runB, "call-3", "run_command", 1, start.plusSeconds(2));

            // finish 只结算 running 状态，不覆盖已终态记录。
            mapper.finish(runA, "call-1", "failed", "EDIT_CONFLICT", "conflict", start.plusSeconds(5));
            mapper.finish(runA, "call-1", "ok", null, "late", start.plusSeconds(9));

            // cancelRunningByRunId 只取消该 run 下仍 running 的记录。
            assertThat(mapper.cancelRunningByRunId(runA, start.plusSeconds(10))).isEqualTo(1);

            // markInterruptedRunning 将遗留 running 标为 interrupted 且不伪造 finished_at。
            assertThat(mapper.markInterruptedRunning()).isEqualTo(1);

            List<AgentRunToolEntity> rows = mapper.byRunIds(List.of(runA, runB));
            assertThat(rows)
                .extracting(
                    AgentRunToolEntity::getToolCallId,
                    AgentRunToolEntity::getState,
                    AgentRunToolEntity::getErrorCode)
                .containsExactly(
                    org.assertj.core.api.Assertions.tuple("call-1", "failed", "EDIT_CONFLICT"),
                    org.assertj.core.api.Assertions.tuple("call-2", "cancelled", null),
                    org.assertj.core.api.Assertions.tuple("call-3", "interrupted", null));
            assertThat(rows.get(0).getFinishedAt()).isEqualTo(start.plusSeconds(5));
            assertThat(rows.get(1).getFinishedAt()).isEqualTo(start.plusSeconds(10));
            assertThat(rows.get(2).getFinishedAt()).isNull();
        }
    }

    private static Long insertRun(AgentRunMapper runs) {
        AgentRunEntity run = new AgentRunEntity();
        run.setProjectId(1L);
        run.setTopicId(1L);
        run.setAgentId(1L);
        run.setCreatedBy(1L);
        run.setInstruction("test");
        run.setStatus(RunStatus.RUNNING);
        runs.insert(run);
        return run.getId();
    }

    private static void insertTool(
        AgentRunToolMapper mapper,
        Long runId,
        String toolCallId,
        String tool,
        int round,
        LocalDateTime startedAt) {
        AgentRunToolEntity entity = new AgentRunToolEntity();
        entity.setRunId(runId);
        entity.setToolCallId(toolCallId);
        entity.setTool(tool);
        entity.setRound(round);
        entity.setState(AgentRunToolEntity.STATE_RUNNING);
        entity.setStartedAt(startedAt);
        mapper.insert(entity);
    }
}
