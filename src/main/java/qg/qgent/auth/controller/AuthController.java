package qg.qgent.auth.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import qg.qgent.auth.dto.*;
import qg.qgent.auth.service.AuthService;
import qg.qgent.common.web.ApiResponse;

import java.util.Map;

/**
 * 认证接口
 * 注册/登录/刷新/重置密码无需已认证 Token。
 * 当前账户资料接口位于 {@code /api/v1/me}，由 user 包的 UserController 提供。
 */
@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /**
     * 注册新用户并签发登录 Token（需先通过邮箱验证码校验）。
     */
    @PostMapping("/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<AuthTokensResponse> register(
        @Valid @RequestBody RegisterRequest body, HttpServletRequest request) {
        return ApiResponse.ok(authService.register(body, fingerprint(request)));
    }

    /**
     * 发送注册邮箱验证码（6 位数字，10 分钟有效）。
     * 邮箱已注册返回 409；限流按 IP+邮箱计，防止验证码轰炸。
     */
    @PostMapping("/auth/register/verification-codes")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<Map<String, String>> sendRegisterCode(
        @Valid @RequestBody SendVerificationCodeRequest body, HttpServletRequest request) {
        authService.sendRegisterCode(body.email(), fingerprint(request));
        return ApiResponse.ok(Map.of("message", "验证码已发送到邮箱，10 分钟内有效"));
    }

    /**
     * 邮箱密码登录并签发新 Token。
     */
    @PostMapping("/auth/login")
    public ApiResponse<AuthTokensResponse> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        return ApiResponse.ok(authService.login(body, fingerprint(request)));
    }

    /**
     * 用 refreshToken 轮换一组新 Token。
     */
    @PostMapping("/auth/refresh")
    public ApiResponse<AuthTokensResponse> refresh(
        @Valid @RequestBody RefreshTokenRequest body) {
        return ApiResponse.ok(authService.refresh(body.refreshToken()));
    }

    /**
     * 注销当前刷新令牌；不需要 Bearer，前端退出时不携带 access token。
     */
    @PostMapping("/auth/logout")
    public ApiResponse<Map<String, Object>> logout(
        @Valid @RequestBody RefreshTokenRequest body) {
        authService.logout(body.refreshToken());
        return ApiResponse.ok(Map.of());
    }

    /**
     * 发起找回密码邮件（未注册邮箱同样返回成功，规避枚举）。
     */
    @PostMapping("/auth/password-reset-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<Map<String, String>> requestReset(
        @Valid @RequestBody PasswordResetRequest body, HttpServletRequest request) {
        authService.requestReset(body.email(), fingerprint(request));
        return ApiResponse.ok(Map.of("message", "如果邮箱已注册，重置邮件将很快发送"));
    }

    /**
     * 用邮箱验证码设置新密码并撤销全部 refreshToken。
     */
    @PostMapping("/auth/password-resets")
    public ApiResponse<Map<String, Object>> reset(
        @Valid @RequestBody ResetPasswordRequest body, HttpServletRequest request) {
        authService.reset(body, fingerprint(request));
        return ApiResponse.ok(Map.of());
    }

    // 获取请求的指纹（IP 地址）
    private String fingerprint(HttpServletRequest request) {
        return request.getRemoteAddr();
    }
}
