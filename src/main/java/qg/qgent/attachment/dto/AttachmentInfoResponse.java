package qg.qgent.attachment.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

/**
 * 附件元数据与短期内容访问地址；不读取文件字节。
 */
public record AttachmentInfoResponse(
    @Schema(description = "附件 ID")
    String attachmentId,

    @Schema(description = "原始文件名")
    String fileName,

    @Schema(description = "MIME 媒体类型")
    String mediaType,

    @Schema(description = "文件大小（字节）")
    Long sizeBytes,

    @Schema(description = "预览类型：IMAGE/PDF/TEXT/CODE/UNSUPPORTED")
    String previewType,

    @Schema(description = "是否可内联预览")
    boolean previewable,

    @Schema(description = "短期内容地址（相对路径，带 token 查询参数）")
    String contentUrl,

    @Schema(description = "contentUrl 过期时间")
    LocalDateTime expiresAt) {
}
