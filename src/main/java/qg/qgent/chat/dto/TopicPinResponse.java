package qg.qgent.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 设置 / 取消Topic 置顶接口响应：返回该 Topic最新的置顶状态。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TopicPinResponse {

    // 项目Topic ID。
    @Schema(description = "项目Topic ID")
    private String topicId;

    // 设置后的置顶状态：true 置顶，false 取消置顶。
    @Schema(description = "设置后的置顶状态：true 置顶，false 取消置顶")
    private Boolean pinned;
}
