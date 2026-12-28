package qg.qgent.skill.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 修改 Skill 内容。
 */
public record SkillUpdateRequest(
    @Schema(description = "新正文，null 表示不修改")
    String content) {
}
