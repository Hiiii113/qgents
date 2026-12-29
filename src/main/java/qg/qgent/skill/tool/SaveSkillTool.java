package qg.qgent.skill.tool;

import lombok.RequiredArgsConstructor;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.skill.service.SkillService;

import static qg.qgent.project.storage.ProjectDirectoryService.CONTAINER_SKILLS_ROOT;

@RequiredArgsConstructor
public class SaveSkillTool {
    private final SkillService skills;
    private final Long actor;
    private final Long projectId;

    @Tool(name = "save_skill", description = "Register a project skill or refresh its catalog metadata from SKILL.md. "
        + "SKILL.md requires YAML name and description and a non-empty body. Catalog changes appear in future runs.")
    public ToolOutput saveSkill(
        @ToolParam(description = "Directory name or /qgents/skills/<directory_name>") String directory) {
        String prefix = CONTAINER_SKILLS_ROOT + "/";
        String name = normalizeDirectory(directory, prefix);
        return ToolErrors.execute("SKILL_SAVE_FAILED", "Failed to save skill", () -> {
            var saved = skills.saveSkill(actor, projectId, name);
            return ToolOutput.ok((saved.created() ? "Registered" : "Updated") + " skill " + saved.name()
                + " (ID " + saved.id() + ") at " + prefix + saved.directoryName() + ".");
        });
    }

    private static String normalizeDirectory(String directory, String prefix) {
        if (directory == null) {
            return null;
        }
        String normalized = directory.trim();
        if (normalized.startsWith(prefix)) {
            normalized = normalized.substring(prefix.length());
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
