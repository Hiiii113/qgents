package qg.qgent.skill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;

import java.util.List;

/**
 * Skill 数据访问。
 */
@Mapper
public interface SkillMapper extends BaseMapper<SkillEntity> {

    int transition(@Param("skill") SkillEntity skill, @Param("target") String target);

    int refreshMetadata(@Param("skill") SkillEntity skill, @Param("name") String name,
                        @Param("description") String description);

    List<SkillEntity> listSkills(
        @Param("projectId") Long projectId,
        @Param("status") String status);

    default boolean nameExists(Long projectId, String name) {
        return nameExists(projectId, name, null);
    }

    default boolean nameExists(Long projectId, String name, Long excludingId) {
        return exists(Wrappers.<SkillEntity>lambdaQuery()
            .eq(SkillEntity::getProjectId, projectId)
            .eq(SkillEntity::getName, name)
            .ne(excludingId != null, SkillEntity::getId, excludingId));
    }

    default boolean directoryExists(Long projectId, String directoryName) {
        return exists(Wrappers.<SkillEntity>lambdaQuery()
            .eq(SkillEntity::getProjectId, projectId)
            .eq(SkillEntity::getDirectoryName, directoryName));
    }

    default SkillEntity findByDirectoryName(Long projectId, String directoryName) {
        return selectOne(Wrappers.<SkillEntity>lambdaQuery()
            .eq(SkillEntity::getProjectId, projectId)
            .eq(SkillEntity::getDirectoryName, directoryName));
    }

    boolean matchesImportedName(@Param("name") String name, @Param("priorNames") List<String> priorNames);

    List<ContextSkill> listActiveCatalog(@Param("projectId") Long projectId);

    default SkillEntity findActiveById(Long projectId, Long skillId) {
        return selectOne(Wrappers.<SkillEntity>lambdaQuery()
            .eq(SkillEntity::getId, skillId)
            .eq(SkillEntity::getProjectId, projectId)
            .eq(SkillEntity::getStatus, "ACTIVE"));
    }
}
