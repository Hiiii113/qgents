package qg.qgent.skill.tool;

import lombok.extern.slf4j.Slf4j;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.skill.service.SkillService;

import static qg.qgent.project.storage.ProjectDirectoryService.CONTAINER_SKILLS_ROOT;

/**
 * 按需读取已启用的项目 Skill 入口及附属文件路径。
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

    @Tool(
        name = "activate_skill",
        description =
            "Read the latest SKILL.md, directory path, and supplementary file list for an active project skill by ID. "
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
            var skill = skills.activateSkill(actor, projectId, parsedSkillId);
            log.info("skill activated projectId={} skillId={}", projectId, parsedSkillId);
            var output = new StringBuilder("Skill directory: ").append(CONTAINER_SKILLS_ROOT)
                .append('/').append(skill.directoryName()).append("\nSupplementary files:");
            if (skill.supplementaryFiles().isEmpty()) {
                output.append(" none");
            } else {
                skill.supplementaryFiles().forEach(path -> output.append("\n- ").append(path));
            }
            return ToolOutput.ok(output.append("\n\nSKILL.md:\n").append(skill.content()).toString());
        });
    }
}
