package qg.qgent.memory.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

/**
 * Topic记忆正文、归属和最后修改时间；只读接口，正文由后台提炼和Topic 内 Agent 共同维护。
 */
public record TopicMemoryResponse(
    @Schema(description = "所属项目 ID")
    String projectId,

    @Schema(description = "项目Topic ID")
    String topicId,

    @Schema(description = "Topic 记忆正文；尚未提炼时为空字符串")
    String content,

    @Schema(description = "最后修改时间（UTC）；尚未提炼时为空")
    LocalDateTime updatedAt) {
}
