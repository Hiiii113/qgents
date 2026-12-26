package qg.qgent.chat.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 创建 Topic时可同时邀请项目成员及可用 Agent。创建者自动加入。
 */
public record TopicCreateRequest(
    @NotBlank
    @Size(max = 255)
    String title,

    @Size(max = 100)
    @ArraySchema(schema = @Schema(type = "string"))
    List<Long> userIds,

    @Size(max = 100)
    @ArraySchema(schema = @Schema(type = "string"))
    List<Long> agentIds) {

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static TopicCreateRequest fromJson(Input input) {
        return new TopicCreateRequest(input.title, input.userIds, input.agentIds);
    }

    private static class Input {
        public String title;
        public List<Long> userIds = List.of();
        public List<Long> agentIds = List.of();
    }
}
