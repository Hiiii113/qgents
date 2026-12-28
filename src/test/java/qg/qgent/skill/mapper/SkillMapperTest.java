package qg.qgent.skill.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.support.IsolatedMysql;

class SkillMapperTest {

    @Test
    void scopesSkillsByProjectAndStatusWithStableCatalogOrder() throws Exception {
        try (var db = new IsolatedMysql(SkillMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'owner@example.org','Owner','unused'),
                             (2,'other@example.org','Other','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'P1'),(2,1,'P2');
                    """);
            }
            SkillMapper mapper = db.mapper(SkillMapper.class);
            LocalDateTime t0 = LocalDateTime.of(2026, 3, 1, 10, 0, 0);
            SkillEntity first = insert(mapper, 1L, 1L, "first", "项目规范", "ACTIVE", t0);
            SkillEntity disabled = insert(mapper, 1L, 1L, "disabled", "已停用的项目 Skill", "DISABLED", t0.plusMinutes(5));
            SkillEntity second = insert(mapper, 1L, 2L, "second", "操作流程", "ACTIVE", t0.plusMinutes(1));
            SkillEntity otherProject = insert(mapper, 2L, 1L, "other", "其他项目规范", "ACTIVE", t0.plusMinutes(2));

            assertThat(mapper.listActiveCatalog(1L))
                .extracting(ContextSkill::id, ContextSkill::name, ContextSkill::description)
                .containsExactly(
                    tuple(first.getId(), "first", "项目规范"),
                    tuple(second.getId(), "second", "操作流程"));

            assertThat(mapper.listSkills(1L, null, false))
                .extracting(SkillEntity::getId)
                .containsExactly(second.getId(), first.getId());
            assertThat(mapper.listSkills(1L, null, true))
                .extracting(SkillEntity::getId)
                .containsExactly(disabled.getId(), second.getId(), first.getId());

            assertThat(mapper.listSkills(1L, "ACTIVE", true))
                .extracting(SkillEntity::getId)
                .containsExactly(second.getId(), first.getId());

            assertThat(mapper.findActiveById(1L, otherProject.getId())).isNull();
            assertThat(mapper.findActiveById(1L, disabled.getId())).isNull();
            assertThat(mapper.findActiveById(1L, first.getId()).getContent()).isEqualTo("# first");
        }
    }

    private static SkillEntity insert(
        SkillMapper mapper,
        Long projectId,
        Long creator,
        String name,
        String description,
        String status,
        LocalDateTime updatedAt) {
        SkillEntity entity = new SkillEntity();
        entity.setProjectId(projectId);
        entity.setCreatedBy(creator);
        entity.setName(name);
        entity.setDescription(description);
        entity.setContent("# " + name);
        entity.setStatus(status);
        entity.setCreatedAt(updatedAt);
        entity.setUpdatedAt(updatedAt);
        mapper.insert(entity);
        return entity;
    }
}
