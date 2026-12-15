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
            if (nonBlank(message.getId())) meta.add("messageId=" + message.getId());
            if (message.getSequence() != null) meta.add("seq=" + message.getSequence());
            String sender = formatSender(message);
            if (!sender.isEmpty()) meta.add("sender=" + sender);
            out.append(meta);
            String body = excerpt(message.getText());
            if (body.isEmpty() && nonBlank(message.getAttachmentId())) {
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
        if (nonBlank(message.getId())) meta.add("messageId=" + message.getId());
        if (message.getSequence() != null) meta.add("seq=" + message.getSequence());
        String sender = formatSender(message);
        if (!sender.isEmpty()) meta.add("sender=" + sender);
        if (nonBlank(message.getType()) && !"TEXT".equalsIgnoreCase(message.getType())) {
            meta.add("type=" + message.getType());
        }
        if (nonBlank(message.getReplyToId())) meta.add("replyToId=" + message.getReplyToId());
        out.append(meta);
        if (nonBlank(message.getAttachmentId())) {
            out.append('\n').append("attachment: ").append(formatAttachmentRef(message));
        }
        if (message.getText() != null && !message.getText().isEmpty()) {
            out.append('\n').append(message.getText());
        }
        return out.toString();
    }

    static String formatSent(String prefix, MessageResponse sent) {
        if (sent == null) {
            return prefix + ".";
        }
        StringJoiner meta = new StringJoiner(", ");
        if (nonBlank(sent.getId())) meta.add("messageId=" + sent.getId());
        if (sent.getSequence() != null) meta.add("seq=" + sent.getSequence());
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
        if (!nonBlank(message.getSenderType())) {
            return nonBlank(message.getSenderId()) ? message.getSenderId().strip() : "";
        }
        if (!nonBlank(message.getSenderId())) {
            return message.getSenderType().strip();
        }
        return message.getSenderType().strip() + " " + message.getSenderId().strip();
    }

    private static String formatAttachmentRef(ContextMessage message) {
        StringJoiner ref = new StringJoiner(" ");
        ref.add("attachmentId=" + message.getAttachmentId().strip());
        if (nonBlank(message.getFileName())) ref.add("fileName=" + message.getFileName().strip());
        if (nonBlank(message.getMediaType())) ref.add("mediaType=" + message.getMediaType().strip());
        if (message.getSize() != null) ref.add("size=" + message.getSize());
        return ref.toString();
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private ChatToolOutput() {
    }
}
