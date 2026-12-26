package qg.qgent.project.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 项目成员角色变更：PROJECT_ADMIN 或 PROJECT_MEMBER。
 */
public record ProjectMemberUpdateRequest(
    @NotBlank
    String role) {
}
