package qg.qgent.attachment.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.Map;

public record UploadCredential(
    @Schema(description = "上传地址")
    String uploadUrl,

    @Schema(description = "上传方法", example = "PUT")
    String method,

    @Schema(description = "上传请求头")
    Map<String, String> headers,

    @Schema(description = "凭证过期时间（UTC）")
    LocalDateTime expiresAt) {
}
