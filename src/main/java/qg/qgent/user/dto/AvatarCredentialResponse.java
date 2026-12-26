package qg.qgent.user.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import qg.qgent.attachment.storage.AvatarStorageService;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 头像直传凭证响应：客户端用它先直传 OSS（uploadUrl），再携带 objectKey 调确认接口。
 */
public record AvatarCredentialResponse(
    // 头像对象键（avatars/{userId}/{uuid}.{ext}），确认时回传。
    @Schema(description = "头像对象键，确认时原样回传")
    String objectKey,

    // 上传地址（对象存储预签名地址）。
    @Schema(description = "上传地址")
    String uploadUrl,

    // 上传方法，固定 PUT。
    @Schema(description = "上传方法", example = "PUT")
    String method,

    // 上传请求头。
    @Schema(description = "上传请求头")
    Map<String, String> headers,

    // 凭证过期时间（UTC）。
    @Schema(description = "凭证过期时间（UTC）")
    LocalDateTime expiresAt) {

    /**
     * 由存储层签发的凭证组装；凭证字段只在这里赋值一次。
     */
    public AvatarCredentialResponse(AvatarStorageService.AvatarCredential credential) {
        this(
            credential.objectKey(),
            credential.credential().uploadUrl(),
            credential.credential().method(),
            credential.credential().headers(),
            credential.credential().expiresAt());
    }
}
