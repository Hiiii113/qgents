package qg.qgent.skill.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.support.IsolatedMysql;

class SkillMapperTest {

    @Test
    void enforcesVisibilityStatusTagsAndStableCatalogOrder() throws Exception {
        try (var db = new IsolatedMysql(SkillMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'owner@example.org','Owner','unused'),
                             (2,'other@example.org','Other','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'P1');
                    """);
            }
            SkillMapper mapper = db.mapper(SkillMapper.class);
            LocalDateTime t0 = LocalDateTime.of(2026, 3, 1, 10, 0, 0);
            SkillEntity sharedActive = insert(mapper, 1L, 1L, "shared-a", "共享规范", "PROJECT_SHARED", "ACTIVE", List.of("java", "api"), t0);
            SkillEntity ownerPrivateActive = insert(mapper, 1L, 1L, "priv-b", "私有工具", "PRIVATE", "ACTIVE", List.of("local"), t0.plusMinutes(2));
            SkillEntity sharedDisabled = insert(mapper, 1L, 1L, "disabled-c", "已停用的共享 Skill", "PROJECT_SHARED", "DISABLED", List.of("java"), t0.plusMinutes(5));
            SkillEntity otherSharedActive = insert(mapper, 1L, 2L, "shared-d", "他人共享", "PROJECT_SHARED", "ACTIVE", List.of("api"), t0.plusMinutes(1));

            // 目录按 ID 升序返回当前用户可见的已启用 Skill，且正确映射 record 字段。
            assertThat(mapper.listActiveCatalog(1L, 1L))
                .extracting(ContextSkill::id, ContextSkill::name, ContextSkill::description)
                .containsExactly(
                    tuple(sharedActive.getId(), "shared-a", "共享规范"),
                    tuple(ownerPrivateActive.getId(), "priv-b", "私有工具"),
                    tuple(otherSharedActive.getId(), "shared-d", "他人共享"));
            assertThat(mapper.listActiveCatalog(1L, 2L))
                .extracting(ContextSkill::id)
                .containsExactly(sharedActive.getId(), otherSharedActive.getId());

            // 普通成员看不到他人的已停用的共享 Skill与私有 Skill；管理员能看到他人已停用的共享 Skill，仍看不到私有。
            assertThat(mapper.listSkills(1L, 2L, null, null, false))
                .extracting(SkillEntity::getId)
                .containsExactlyInAnyOrder(sharedActive.getId(), otherSharedActive.getId());
            assertThat(mapper.listSkills(1L, 2L, null, null, true))
                .extracting(SkillEntity::getId)
                .containsExactlyInAnyOrder(sharedActive.getId(), otherSharedActive.getId(), sharedDisabled.getId());

            // 标签与状态筛选 + JacksonTypeHandler 往返。
            List<SkillEntity> javaSkills = mapper.listSkills(1L, 1L, "ACTIVE", "java", false);
            assertThat(javaSkills).singleElement().satisfies(found -> {
                assertThat(found.getId()).isEqualTo(sharedActive.getId());
                assertThat(found.getTags()).containsExactly("java", "api");
            });

            // 单条可见已启用查询。
            assertThat(mapper.findVisibleActiveById(1L, 2L, ownerPrivateActive.getId())).isNull();
            assertThat(mapper.findVisibleActiveById(1L, 1L, sharedDisabled.getId())).isNull();
            assertThat(mapper.findVisibleActiveById(1L, 2L, sharedActive.getId()).getTags())
                .containsExactly("java", "api");
        }
    }

    private static SkillEntity insert(
        SkillMapper mapper,
        Long projectId,
        Long creator,
        String name,
        String description,
        String visibility,
        String status,
        List<String> tags,
        LocalDateTime updatedAt) {
        SkillEntity entity = new SkillEntity();
        entity.setProjectId(projectId);
        entity.setCreatedBy(creator);
        entity.setName(name);
        entity.setDescription(description);
        entity.setContent("# " + name);
        entity.setTags(tags);
        entity.setVisibility(visibility);
        entity.setStatus(status);
        entity.setCreatedAt(updatedAt);
        entity.setUpdatedAt(updatedAt);
        mapper.insert(entity);
        return entity;
    }
}
