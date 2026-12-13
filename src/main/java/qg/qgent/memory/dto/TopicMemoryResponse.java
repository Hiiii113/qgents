package qg.qgent.memory.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Topic记忆正文、归属和最后修改时间；只读接口，正文由后台提炼和Topic 内 Agent 共同维护。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TopicMemoryResponse {

    @Schema(description = "所属项目 ID")
    private String projectId;

    @Schema(description = "项目Topic ID")
    private String topicId;

    @Schema(description = "Topic 记忆正文；尚未提炼时为空字符串")
    private String content;

    @Schema(description = "最后修改时间（UTC）；尚未提炼时为空")
    private LocalDateTime updatedAt;
}
