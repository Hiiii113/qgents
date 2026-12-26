package qg.qgent.auth.dto;

import qg.qgent.user.dto.UserResponse;

public record AuthTokensResponse(
    String accessToken,
    long accessTokenExpiresIn,
    String refreshToken,
    long refreshTokenExpiresIn,
    UserResponse user) {
}
