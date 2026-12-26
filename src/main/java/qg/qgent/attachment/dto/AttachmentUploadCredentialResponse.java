package qg.qgent.attachment.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.Map;

public record AttachmentUploadCredentialResponse(
    @Schema(description = "附件 ID")
    String attachmentId,

    @Schema(description = "上传地址")
    String uploadUrl,

    @Schema(description = "上传方法", example = "PUT")
    String method,

    @Schema(description = "凭证过期时间（UTC）")
    LocalDateTime expiresAt,

    @Schema(description = "上传请求头")
    Map<String, String> headers) {

    /**
     * 由附件 ID 与存储层签发的凭证组装；凭证字段只在这里赋值一次。
     */
    public AttachmentUploadCredentialResponse(String attachmentId, UploadCredential credential) {
        this(
            attachmentId,
            credential.uploadUrl(),
            credential.method(),
            credential.expiresAt(),
            credential.headers());
    }
}
