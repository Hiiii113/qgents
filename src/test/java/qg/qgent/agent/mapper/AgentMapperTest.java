package qg.qgent.agent.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.support.IsolatedMysql;

class AgentMapperTest {

    @Test
    void queriesAndStateTransitionsEnforcePendingActiveDisabledAndLimitRules() throws Exception {
        try (var db = new IsolatedMysql(AgentMapper.class)) {
            seedProjectAndUsers(db);
            AgentMapper mapper = db.mapper(AgentMapper.class);

            AgentEntity defaultAgent = insertAgent(mapper, 1L, "默认助手", true, AgentEntity.STATUS_ACTIVE, null);
            AgentEntity activeCustom = insertAgent(mapper, 1L, "评审助手", false, AgentEntity.STATUS_ACTIVE, 2L);
            AgentEntity pendingToApprove = insertAgent(mapper, 1L, "测试助手", false, AgentEntity.STATUS_PENDING, 2L);
            AgentEntity pendingToReject = insertAgent(mapper, 1L, "安全助手", false, AgentEntity.STATUS_PENDING, 2L);
            insertAgent(mapper, 2L, "其他项目助手", true, AgentEntity.STATUS_ACTIVE, null);

            assertThat(mapper.selectDefaultAgent(1L).getId()).isEqualTo(defaultAgent.getId());
            assertThat(mapper.selectActiveByProject(1L))
                .extracting(AgentEntity::getId)
                .containsExactly(defaultAgent.getId(), activeCustom.getId());
            assertThat(mapper.selectPendingByProject(1L))
                .extracting(AgentEntity::getId)
                .containsExactly(pendingToApprove.getId(), pendingToReject.getId());
            assertThat(mapper.countCountedByProject(1L)).isEqualTo(4);

            // 审批通过只对 PENDING 生效，重复审批返回 0。
            assertThat(mapper.activate(pendingToApprove.getId(), 1L)).isEqualTo(1);
            assertThat(mapper.activate(pendingToApprove.getId(), 1L)).isZero();
            AgentEntity activated = mapper.selectById(pendingToApprove.getId());
            assertThat(activated.getStatus()).isEqualTo(AgentEntity.STATUS_ACTIVE);
            assertThat(activated.getApprovedBy()).isEqualTo(1L);
            assertThat(activated.getApprovedAt()).isNotNull();

            // 拒绝申请释放数量上限，且不能再次审批或拒绝。
            assertThat(mapper.reject(pendingToReject.getId(), 1L)).isEqualTo(1);
            assertThat(mapper.reject(pendingToReject.getId(), 1L)).isZero();
            assertThat(mapper.activate(pendingToReject.getId(), 1L)).isZero();
            assertThat(mapper.countCountedByProject(1L)).isEqualTo(3);

            // 停用与重新启用按当前状态原子推进。
            assertThat(mapper.disable(activeCustom.getId())).isEqualTo(1);
            assertThat(mapper.disable(activeCustom.getId())).isZero();
            assertThat(mapper.selectActiveByProject(1L))
                .extracting(AgentEntity::getId)
                .containsExactly(defaultAgent.getId(), pendingToApprove.getId());
            assertThat(mapper.enable(activeCustom.getId())).isEqualTo(1);
            assertThat(mapper.enable(activeCustom.getId())).isZero();
            assertThat(mapper.selectById(activeCustom.getId()).getStatus())
                .isEqualTo(AgentEntity.STATUS_ACTIVE);
        }
    }

    private static void seedProjectAndUsers(IsolatedMysql db) throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash)
                  VALUES (1,'admin@example.org','Admin','unused'),
                         (2,'member@example.org','Member','unused');
                INSERT INTO projects(id,created_by,name)
                  VALUES (1,1,'P1'),(2,1,'P2');
                """);
        }
    }

    private static AgentEntity insertAgent(
        AgentMapper mapper,
        Long projectId,
        String name,
        boolean defaultAgent,
        String status,
        Long proposedBy) {
        AgentEntity entity = new AgentEntity();
        entity.setProjectId(projectId);
        entity.setName(name);
        entity.setDefaultAgent(defaultAgent);
        entity.setStatus(status);
        entity.setProposedBy(proposedBy);
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.insert(entity);
        return entity;
    }
}
