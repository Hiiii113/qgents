package qg.qgent.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RegisterRequest(
    @NotBlank
    @Email
    @Size(max = 320)
    String email,

    // 注册邮箱验证码：先调 POST /auth/register/verification-codes 发送到邮箱，注册时必填校验。
    @NotBlank
    @Size(min = 6, max = 6)
    String verificationCode,

    @NotBlank
    @Size(max = 72)
    String password,

    @NotBlank
    @Size(max = 120)
    String displayName) {
}
