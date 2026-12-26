package qg.qgent.user.dto;

import jakarta.validation.constraints.Size;

public record UserUpdateRequest(
    @Size(min = 1, max = 120)
    String displayName,

    @Size(max = 2048)
    String avatarUrl) {
}
