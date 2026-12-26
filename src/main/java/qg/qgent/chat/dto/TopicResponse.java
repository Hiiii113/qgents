package qg.qgent.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 项目Topic视图，包含消息摘要及当前用户的未读和置顶状态。
 */
public record TopicResponse(
    @Schema(description = "Topic ID")
    String id,

    @Schema(description = "所属项目 ID")
    String projectId,

    @Schema(description = "Topic 标题")
    String title,

    @Schema(description = "Topic 创建者用户 ID")
    String createdBy,

    @Schema(description = "最近消息时间（ISO8601 UTC）")
    String lastMessageAt,

    @Schema(description = "最近活跃时间（ISO8601 UTC）")
    String latestActivityAt,

    @Schema(description = "最新消息摘要（发送者昵称 + 文本），从未发言为空")
    TopicLatestMessage latestMessage,

    @Schema(description = "创建时间（ISO8601 UTC）")
    String createdAt,

    @Schema(description = "Topic 内用户及 Agent 数")
    Long memberCount,

    @Schema(description = "当前用户在该 Topic的未读消息数（排除本人消息），≥ 0")
    Long unreadCount,

    @Schema(description = "当前用户在该 Topic被 @ 的未读消息数（排除本人消息），≥ 0")
    Long mentionedUnread,

    @Schema(description = "当前用户是否置顶该 Topic（个人偏好，默认 false）")
    Boolean pinned,

    // 默认 Topic随项目创建，用户成员与项目同步。
    Boolean defaultTopic) {
}
