package qg.qgent.attachment.dto;

import io.swagger.v3.oas.annotations.media.Schema;

public record AttachmentStatusResponse(
    @Schema(description = "附件 ID")
    String attachmentId,

    @Schema(description = "附件状态")
    String status) {
}
