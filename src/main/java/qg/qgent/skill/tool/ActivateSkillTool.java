package qg.qgent.skill.tool;

import lombok.extern.slf4j.Slf4j;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.service.SkillService;

/**
 * 按需读取已发布且当前用户可见的项目 Skill 完整正文。
 */
@Slf4j
public class ActivateSkillTool {

    private final SkillService skills;
    private final Long actor;
    private final Long projectId;

    public ActivateSkillTool(SkillService skills, Long actor, Long projectId) {
        this.skills = skills;
        this.actor = actor;
        this.projectId = projectId;
    }

    /**
     * 读取已发布且当前用户可见的项目 Skill 最新正文。
     */
    @Tool(
        name = "activate_skill",
        description =
            "Read the latest full content of a published project skill by ID from the skills catalog. "
                + "Call on demand whenever a skill is needed; can be called again to re-read updated content.")
    public ToolOutput activateSkill(
        @ToolParam(description = "Numeric skill ID from the skills catalog") String skillId) {
        Long parsedSkillId;
        try {
            parsedSkillId = Long.valueOf(skillId == null ? "" : skillId.trim());
        } catch (IllegalArgumentException exception) {
            return ToolOutput.error(
                "INVALID_ARGUMENT", "skillId must be a valid numeric skill ID");
        }
        return ToolErrors.execute("SKILL_UNAVAILABLE", "Failed to activate skill", () -> {
            try {
                SkillEntity skill = skills.activateSkill(actor, projectId, parsedSkillId);
                log.info("skill activated projectId={} skillId={}", projectId, parsedSkillId);
                return ToolOutput.ok(skill.getContent());
            } catch (ApiException exception) {
                log.info(
                    "skill activation denied projectId={} skillId={} code={}",
                    projectId,
                    parsedSkillId,
                    exception.code());
                return ToolOutput.error(exception.code(), errorMessage(exception));
            } catch (RuntimeException exception) {
                log.info(
                    "skill activation denied projectId={} skillId={} category={}",
                    projectId,
                    parsedSkillId,
                    exception.getClass().getSimpleName());
                throw exception;
            }
        });
    }

    private static String errorMessage(ApiException exception) {
        String code = exception.code();
        if ("SKILL_NOT_AVAILABLE".equals(code)) {
            return "Skill does not exist, is not published, or is not accessible";
        }
        if ("PROJECT_NOT_FOUND".equals(code)) {
            return "Project does not exist or is not accessible";
        }
        String message = exception.getMessage();
        return message == null || message.isBlank() ? "Skill unavailable" : message.strip();
    }
}
