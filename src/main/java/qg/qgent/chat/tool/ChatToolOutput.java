package qg.qgent.chat.tool;

import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.dto.MessageResponse;

import java.util.List;
import java.util.StringJoiner;

/**
 * 聊天检索与读取工具的模型可见文本格式化：有界摘录（每条 200 字），省略空字段，保留原文。
 */
final class ChatToolOutput {

    private static final int MAX_EXCERPT_CHARS = 200;

    static String formatSearch(Long topicId, List<ContextMessage> messages, int limit, boolean truncated) {
        int count = Math.min(messages.size(), limit);
        if (count == 0) {
            return "No matching messages in conversation " + topicId + ".";
        }
        StringBuilder out = new StringBuilder();
        out.append("Matches in conversation ").append(topicId).append(" (showing ").append(count);
        if (truncated) {
            out.append(", truncated; increase limit up to 50 or refine query for more");
        }
        out.append("):");
        for (int i = 0; i < count; i++) {
            ContextMessage message = messages.get(i);
            out.append("\n- ");
            StringJoiner meta = new StringJoiner(" ");
            if (nonBlank(message.id())) meta.add("messageId=" + message.id());
            if (message.sequence() != null) meta.add("seq=" + message.sequence());
            String sender = formatSender(message);
            if (!sender.isEmpty()) meta.add("sender=" + sender);
            out.append(meta);
            String body = excerpt(message.text());
            if (body.isEmpty() && nonBlank(message.attachmentId())) {
                body = formatAttachmentRef(message);
            }
            if (!body.isEmpty()) {
                out.append(": ").append(body);
            }
        }
        return out.toString();
    }

    static String formatMessage(Long topicId, ContextMessage message) {
        StringBuilder out = new StringBuilder();
        StringJoiner meta = new StringJoiner(" ");
        meta.add("conversation=" + topicId);
        if (nonBlank(message.id())) meta.add("messageId=" + message.id());
        if (message.sequence() != null) meta.add("seq=" + message.sequence());
        String sender = formatSender(message);
        if (!sender.isEmpty()) meta.add("sender=" + sender);
        if (nonBlank(message.type()) && !"TEXT".equalsIgnoreCase(message.type())) {
            meta.add("type=" + message.type());
        }
        if (nonBlank(message.replyToId())) meta.add("replyToId=" + message.replyToId());
        out.append(meta);
        if (nonBlank(message.attachmentId())) {
            out.append('\n').append("attachment: ").append(formatAttachmentRef(message));
        }
        if (message.text() != null && !message.text().isEmpty()) {
            out.append('\n').append(message.text());
        }
        return out.toString();
    }

    static String formatSent(String prefix, MessageResponse sent) {
        if (sent == null) {
            return prefix + ".";
        }
        StringJoiner meta = new StringJoiner(", ");
        if (nonBlank(sent.id())) meta.add("messageId=" + sent.id());
        if (sent.sequence() != null) meta.add("seq=" + sent.sequence());
        return meta.length() == 0 ? prefix + "." : prefix + " (" + meta + ").";
    }

    static String excerpt(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String singleLine = text.replace('\n', ' ').replace('\r', ' ').strip();
        return singleLine.length() <= MAX_EXCERPT_CHARS
            ? singleLine
            : singleLine.substring(0, MAX_EXCERPT_CHARS) + "...";
    }

    private static String formatSender(ContextMessage message) {
        if (!nonBlank(message.senderType())) {
            return nonBlank(message.senderId()) ? message.senderId().strip() : "";
        }
        if (!nonBlank(message.senderId())) {
            return message.senderType().strip();
        }
        return message.senderType().strip() + " " + message.senderId().strip();
    }

    private static String formatAttachmentRef(ContextMessage message) {
        StringJoiner ref = new StringJoiner(" ");
        ref.add("attachmentId=" + message.attachmentId().strip());
        if (nonBlank(message.fileName())) ref.add("fileName=" + message.fileName().strip());
        if (nonBlank(message.mediaType())) ref.add("mediaType=" + message.mediaType().strip());
        if (message.size() != null) ref.add("size=" + message.size());
        return ref.toString();
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private ChatToolOutput() {
    }
}
