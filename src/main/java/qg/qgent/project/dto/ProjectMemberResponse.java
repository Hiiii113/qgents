package qg.qgent.project.dto;

public record ProjectMemberResponse(
    String userId,
    String displayName,
    String email,
    String avatarUrl,
    String role) {
}
