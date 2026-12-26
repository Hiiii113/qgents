package qg.qgent.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 项目资料、当前用户角色、成员数和头像。
 */
public record ProjectResponse(
    String id,
    String name,
    String description,
    String role,
    String status,

    // 项目成员数（project_members 计数）。
    @Schema(description = "项目成员数")
    Long memberCount,

    // 项目头像 URL（OSS 公共读长期地址，可为空）。
    @Schema(description = "项目头像 URL")
    String avatarUrl) {
}
