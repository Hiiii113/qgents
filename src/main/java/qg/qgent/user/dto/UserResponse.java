package qg.qgent.user.dto;

public record UserResponse(
    String id,
    String email,
    String displayName,
    String avatarUrl) {
}
