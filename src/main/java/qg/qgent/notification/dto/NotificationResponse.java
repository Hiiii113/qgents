package qg.qgent.notification.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 通知列表响应，包含通知内容、已读状态与跳转资源。
 */
public record NotificationResponse(
    @Schema(description = "通知 ID")
    String id,

    @Schema(description = "通知类型：MESSAGE_MENTION/PROJECT_ADDED")
    String kind,

    @Schema(description = "一行标题")
    String title,

    @Schema(description = "补充说明")
    String description,

    @Schema(description = "是否已读")
    Boolean isRead,

    @Schema(description = "产生时间（ISO8601 UTC）")
    String createdAt,

    @Schema(description = "所属项目 ID")
    String projectId,

    @Schema(description = "来源项目Topic ID")
    String topicId,

    @Schema(description = "关联资源 ID，用于定位消息、邀请或成员")
    String resourceId) {
}
