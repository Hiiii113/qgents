package qg.qgent.harness.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.support.IsolatedMysql;

class AgentRunMapperTest {

    @Test
    void selectsRecentRootsWithActiveOnlyFilterAndOrdersChildrenById() throws Exception {
        try (var db = new IsolatedMysql(AgentRunMapper.class)) {
            var mapper = db.mapper(AgentRunMapper.class);
            AgentRunEntity succeededRoot = insert(mapper, 1L, null, RunStatus.SUCCEEDED);
            AgentRunEntity runningRoot = insert(mapper, 2L, null, RunStatus.RUNNING);
            AgentRunEntity cancellingRoot = insert(mapper, 3L, null, RunStatus.CANCELLING);
            insert(mapper, 11L, runningRoot.getId(), RunStatus.RUNNING);
            insert(mapper, 10L, cancellingRoot.getId(), RunStatus.RUNNING);

            assertThat(mapper.selectRecentRoots(1L, 1L, false, 20))
                .extracting(AgentRunEntity::getId)
                .containsExactlyInAnyOrder(
                    succeededRoot.getId(), runningRoot.getId(), cancellingRoot.getId());
            assertThat(mapper.selectRecentRoots(1L, 1L, true, 20))
                .extracting(AgentRunEntity::getId)
                .containsExactlyInAnyOrder(runningRoot.getId(), cancellingRoot.getId());
            assertThat(mapper.selectChildrenByParentIds(List.of(runningRoot.getId(), cancellingRoot.getId())))
                .extracting(AgentRunEntity::getId)
                .containsExactly(10L, 11L);
        }
    }

    private static AgentRunEntity insert(
        AgentRunMapper mapper, Long id, Long parentRunId, RunStatus status) {
        var run = new AgentRunEntity();
        run.setId(id);
        run.setParentRunId(parentRunId);
        run.setProjectId(1L);
        run.setTopicId(1L);
        run.setAgentId(1L);
        run.setCreatedBy(1L);
        run.setInstruction("test");
        run.setStatus(status);
        mapper.insert(run);
        return run;
    }
}
