package qg.qgent.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 标记已读接口响应：读完会话消息后返回推进后的已读游标与清零的未读数。
 */
public record TopicReadResponse(
    // 项目Topic ID。
    @Schema(description = "项目Topic ID")
    String topicId,

    // 推进后的已读游标（= 该 Topic最新消息 sequence）。
    @Schema(description = "推进后的已读游标（= 该 Topic最新消息 sequence）")
    Long lastReadSequenceNo,

    // 未读数，恒为 0（推进后）。
    @Schema(description = "未读数，恒为 0（推进后）")
    Long unreadCount) {
}
