package qg.qgent.skill.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import qg.qgent.user.dto.UserSummary;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Skill 视图。
 */
public record SkillResponse(
    @Schema(description = "Skill ID")
    String id,

    @Schema(description = "所属项目 ID")
    String projectId,

    @Schema(description = "Skill 名称")
    String name,

    @Schema(description = "Skill 用途描述")
    String description,

    @Schema(description = "完整 SKILL.md 内容")
    String content,

    @Schema(description = "标签列表")
    List<String> tags,

    @Schema(description = "可见性：PRIVATE / PROJECT_SHARED")
    String visibility,

    @Schema(description = "状态：DRAFT / PENDING_REVIEW / PUBLISHED / REJECTED / ARCHIVED")
    String status,

    @Schema(description = "创建者摘要")
    UserSummary creator,

    @Schema(description = "最近审核者摘要")
    UserSummary reviewer,

    @Schema(description = "最近驳回原因")
    String rejectionReason,

    @Schema(description = "最近审核时间（UTC）")
    LocalDateTime reviewedAt,

    @Schema(description = "创建时间（UTC）")
    LocalDateTime createdAt,

    @Schema(description = "更新时间（UTC）")
    LocalDateTime updatedAt) {
}
