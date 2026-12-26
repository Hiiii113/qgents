package qg.qgent.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 项目资料、当前用户角色、成员数和头像。
 */
@Data
@NoArgsConstructor
public class ProjectResponse {
    private String id;
    private String name;
    private String description;
    private String role;
    private String status;

    // 项目成员数（project_members 计数）。
    @Schema(description = "项目成员数")
    private Long memberCount;

    // 项目头像 URL（OSS 公共读长期地址，可为空）。
    @Schema(description = "项目头像 URL")
    private String avatarUrl;

    public ProjectResponse(
        String id,
        String name,
        String description,
        String role,
        String status,
        Long memberCount) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.role = role;
        this.status = status;
        this.memberCount = memberCount;
    }
}
