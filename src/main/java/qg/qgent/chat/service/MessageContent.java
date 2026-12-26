package qg.qgent.chat.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.common.web.ApiException;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class MessageContent {
    private static final Logger log = LoggerFactory.getLogger(MessageService.class);
    private static final Set<String> PUBLIC_TYPES = Set.of("TEXT", "IMAGE", "FILE");

    private final ObjectMapper mapper;

    MessageContent(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    String normalizeAndValidate(String type, Map<String, Object> content) {
        String normalized = normalizeType(type);
        validateContent(normalized, content);
        return normalized;
    }

    String agentInstruction(MessageEntity message) {
        Map<String, Object> content = readContent(message.getContent());
        Object text = content.get("text");
        return text instanceof String value ? value : message.getContent();
    }

    String extractTextPreview(MessageEntity message) {
        if (message == null || message.getContent() == null || message.getContent().isBlank()) {
            return "";
        }
        try {
            Map<String, Object> content = readContent(message.getContent());
            if (content != null && content.get("text") instanceof String text && !text.isBlank()) {
                return text.length() <= 60 ? text : text.substring(0, 60) + "…";
            }
            return "";
        } catch (RuntimeException e) {
            log.warn(
                "message text preview extract failed, messageId={}: {}",
                message.getId(),
                e.getMessage());
            return "";
        }
    }

    private String normalizeType(String type) {
        if (type == null) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_TYPE_INVALID", "不支持的消息类型");
        }
        String normalized = type.trim().toUpperCase(Locale.ROOT);
        if (!PUBLIC_TYPES.contains(normalized)) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_TYPE_INVALID", "不支持的消息类型");
        }
        return normalized;
    }

    private void validateContent(String type, Map<String, Object> content) {
        if (content == null || content.isEmpty()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_CONTENT_INVALID", "消息内容不能为空");
        }
        switch (type) {
            case "TEXT" -> {
                requireField(content, "text", "文本消息缺少 text 字段");
            }
            case "IMAGE", "FILE" -> requireField(content, "attachmentId", type + " 消息缺少 attachmentId 字段");
            default -> throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_TYPE_INVALID", "不支持的消息类型");
        }
    }

    private void requireField(Map<String, Object> content, String field, String message) {
        Object value = content.get(field);
        if (!(value instanceof String s) || s.isBlank()) {
            throw new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY, "MESSAGE_CONTENT_INVALID", message);
        }
    }

    String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("消息内容序列化失败", e);
        }
    }

    private Map<String, Object> readContent(String json) {
        try {
            return mapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalStateException("消息内容解析失败", e);
        }
    }
}
