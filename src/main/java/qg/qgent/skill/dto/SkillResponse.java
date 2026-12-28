package qg.qgent.skill.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import qg.qgent.user.dto.UserSummary;

import java.time.LocalDateTime;

/**
 * Skill 视图。
 */
public record SkillResponse(
    @Schema(description = "Skill ID")
    String id,

    @Schema(description = "所属项目 ID")
    String projectId,

    @Schema(description = "Skill 目录名")
    String directoryName,

    @Schema(description = "Skill 名称")
    String name,

    @Schema(description = "Skill 用途描述")
    String description,

    @Schema(description = "目录内文件数量")
    int fileCount,

    @Schema(description = "状态：ACTIVE / DISABLED")
    String status,

    @Schema(description = "创建者摘要")
    UserSummary creator,

    @Schema(description = "创建时间（UTC）")
    LocalDateTime createdAt,

    @Schema(description = "更新时间（UTC）")
    LocalDateTime updatedAt) {
}
