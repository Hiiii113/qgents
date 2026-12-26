package qg.qgent.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ResetPasswordRequest(
    @NotBlank
    @Email
    @Size(max = 320)
    String email,

    // 邮箱收到的 6 位数字验证码。
    @NotBlank
    @Size(min = 6, max = 6)
    String token,

    @NotBlank
    @Size(max = 72)
    String newPassword) {
}
