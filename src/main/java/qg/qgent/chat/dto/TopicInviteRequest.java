package qg.qgent.chat.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 向已有Topic追加成员，不替换已加入的成员。
 */
public record TopicInviteRequest(
    @Size(max = 100)
    @ArraySchema(schema = @Schema(type = "string"))
    List<Long> userIds,

    @Size(max = 100)
    @ArraySchema(schema = @Schema(type = "string"))
    List<Long> agentIds) {

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static TopicInviteRequest fromJson(Input input) {
        return new TopicInviteRequest(input.userIds, input.agentIds);
    }

    private static class Input {
        public List<Long> userIds = List.of();
        public List<Long> agentIds = List.of();
    }
}
