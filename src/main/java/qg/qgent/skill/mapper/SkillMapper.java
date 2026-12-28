package qg.qgent.skill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.service.SkillDocument;

import java.util.List;

/**
 * Skill 数据访问。
 */
@Mapper
public interface SkillMapper extends BaseMapper<SkillEntity> {

    int updateContent(
        @Param("skill") SkillEntity skill,
        @Param("document") SkillDocument document);

    int transition(@Param("skill") SkillEntity skill, @Param("target") String target);

    List<SkillEntity> listSkills(
        @Param("projectId") Long projectId,
        @Param("status") String status,
        @Param("admin") boolean admin);

    List<ContextSkill> listActiveCatalog(@Param("projectId") Long projectId);

    default SkillEntity findActiveById(Long projectId, Long skillId) {
        return selectOne(Wrappers.<SkillEntity>lambdaQuery()
            .eq(SkillEntity::getId, skillId)
            .eq(SkillEntity::getProjectId, projectId)
            .eq(SkillEntity::getStatus, "ACTIVE"));
    }
}
