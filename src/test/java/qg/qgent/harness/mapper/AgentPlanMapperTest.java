package qg.qgent.harness.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import qg.qgent.support.IsolatedMysql;

class AgentPlanMapperTest {

    @Test
    void upsertsWithMonotonicRevisionAndSelectsByTopicAndAgent() throws Exception {
        try (var db = new IsolatedMysql(AgentPlanMapper.class)) {
            db.seedPlanMembers();
            var mapper = db.mapper(AgentPlanMapper.class);
            var now = LocalDateTime.of(2026, 4, 1, 10, 0, 0);

            mapper.upsert(1L, 1L, 1L, "[{\"content\":\"a\",\"status\":\"pending\"}]", now);
            assertThat(mapper.selectByTopicAndAgent(1L, 1L).getRevision()).isEqualTo(1L);

            mapper.upsert(1L, 1L, 1L, "[{\"content\":\"a\",\"status\":\"completed\"}]", now.plusSeconds(3));
            var updated = mapper.selectByTopicAndAgent(1L, 1L);
            assertThat(updated.getRevision()).isEqualTo(2L);
            assertThat(updated.getStepsJson()).contains("completed");

            mapper.upsert(1L, 1L, 2L, "[]", now.plusSeconds(4));
            mapper.upsert(1L, 2L, 1L, "[]", now.plusSeconds(5));
            assertThat(mapper.selectByProjectAndTopic(1L, 1L))
                .extracting("agentId")
                .containsExactly(2L, 1L);
            assertThat(mapper.selectByProjectAndTopic(2L, 1L)).isEmpty();
        }
    }
}
