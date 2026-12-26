package qg.qgent.skill.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 审核拒绝请求，必须填写原因。
 */
public record RejectRequest(
    // 驳回原因（必填）。
    @NotBlank
    @Size(max = 2048)
    @Schema(description = "驳回原因（必填）", maxLength = 2048, requiredMode = Schema.RequiredMode.REQUIRED)
    String reason) {
}
