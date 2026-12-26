package qg.qgent.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Topic 内用户和 Agent 的成员视图；默认 Topic用户来自项目成员，受限 Topic用户来自邀请名单。
 */
public record TopicMemberResponse(
    // 成员 ID（用户 ID 或 Agent ID）。
    @Schema(description = "成员 ID（用户 ID 或 Agent ID）")
    String id,

    // 成员昵称（用户 displayName 或 Agent name）。
    @Schema(description = "成员昵称")
    String displayName,

    // 用户或 Agent 的头像 URL，可为空。
    @Schema(description = "成员头像 URL")
    String avatarUrl,

    // 成员登录邮箱；仅 USER 成员返回，AGENT 成员为 null（前端按成员类型隐藏邮箱行）。
    @Schema(description = "成员登录邮箱（仅 USER；AGENT 为 null）")
    String email,

    // 成员类型：USER / AGENT。
    @Schema(description = "成员类型：USER / AGENT")
    String memberType,

    // Agent 职责描述；仅 AGENT 成员返回，USER 为 null。
    @Schema(description = "Agent 职责描述（仅 AGENT；USER 为 null）")
    String description) {

    public TopicMemberResponse(
        String id, String displayName, String avatarUrl, String email, String memberType) {
        this(id, displayName, avatarUrl, email, memberType, null);
    }
}
