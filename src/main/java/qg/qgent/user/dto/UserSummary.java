package qg.qgent.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 用户摘要，用于 Skill/Memory 响应中的创建者、审核者展示。
 */
public record UserSummary(
    // 用户 ID。
    @Schema(description = "用户 ID")
    String id,

    // 昵称。
    @Schema(description = "昵称")
    String displayName,

    // 头像 URL，可为空。
    @Schema(description = "头像 URL")
    String avatarUrl) {
}
