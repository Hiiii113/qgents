package qg.qgent.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.Map;

/**
 * Topic 消息视图，供聊天列表与单条消息定位使用。
 */
public record MessageResponse(
    // 消息 ID。
    @Schema(description = "消息 ID")
    String id,

    // 所属项目Topic ID。
    @Schema(description = "所属项目Topic ID")
    String topicId,

    // Topic 内单调递增序号。
    @Schema(description = "Topic 内单调递增序号")
    Long sequence,

    // 消息类型：TEXT/IMAGE/FILE/SYSTEM。
    @Schema(description = "消息类型：TEXT/IMAGE/FILE/SYSTEM")
    String type,

    // 结构化内容对象。
    @Schema(description = "结构化内容对象")
    Map<String, Object> content,

    // 发送者 ID；SYSTEM 消息为空。
    @Schema(description = "发送者 ID；SYSTEM 消息为空")
    String senderId,

    // 发送者类型：USER / AGENT / SYSTEM。
    @Schema(description = "发送者类型：USER / AGENT / SYSTEM")
    String senderType,

    // 发送者显示名称（用户 displayName 或 Agent name）；SYSTEM 消息为空。
    @Schema(description = "发送者显示名称")
    String senderName,

    // 回复或引用的原消息 ID；为空表示无回复。
    @Schema(description = "回复或引用的原消息 ID")
    String replyToId,

    // 提及对象列表。
    @Schema(description = "提及对象列表")
    List<Mention> mentions,

    // 发送方客户端去重 ID；Agent 回复为 qgent-reply:<rootRunId>。
    @Schema(description = "发送方客户端去重 ID")
    String clientMessageId,

    // 发送时间（ISO8601 UTC，带时区后缀 Z）。
    @Schema(description = "发送时间（ISO8601 UTC）")
    String createdAt) {
}
