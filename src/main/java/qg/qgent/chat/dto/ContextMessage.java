package qg.qgent.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Agent 上下文中的消息，保留消息标识、回复关系和发送者；图片及文件包含供按需加载的附件信息。
 */
public record ContextMessage(
    String id,
    String replyToId,

    // Topic 内单调递增序号。
    @Schema(description = "Topic 内单调递增序号")
    Long sequence,

    // 消息类型：TEXT/IMAGE/FILE/SYSTEM。
    @Schema(description = "消息类型")
    String type,

    // 发送者类型：USER / AGENT / SYSTEM。
    @Schema(description = "发送者类型：USER / AGENT / SYSTEM")
    String senderType,

    // 发送者 ID（用户或 Agent），可为空。
    @Schema(description = "发送者 ID（用户或 Agent）")
    String senderId,

    // 消息正文（从结构化 content 提取的文本；IMAGE/FILE 无正文时为空串，由渲染层生成附件引用）。
    @Schema(description = "消息正文")
    String text,

    // 附件 ID（IMAGE/FILE 消息，十进制字符串）；其他类型为空。需要内容时用 read_attachment 读取。
    @Schema(description = "附件 ID（IMAGE/FILE 消息）")
    String attachmentId,

    // 附件原始文件名（IMAGE/FILE 消息），可为空。
    @Schema(description = "附件原始文件名（IMAGE/FILE 消息）")
    String fileName,

    // 附件 MIME 类型（IMAGE/FILE 消息），可为空。
    @Schema(description = "附件 MIME 类型（IMAGE/FILE 消息）")
    String mediaType,

    // 消息声明的附件大小（字节），仅供展示；实际读取以服务端附件记录为准。
    @Schema(description = "附件大小（字节，仅展示）")
    Long size) {
}
