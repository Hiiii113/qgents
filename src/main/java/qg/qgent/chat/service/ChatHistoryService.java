package qg.qgent.chat.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.web.ApiException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 按Topic 成员权限读取近期消息、搜索聊天和转换结构化正文。
 */
@Service
@RequiredArgsConstructor
public class ChatHistoryService {
    private static final Pattern DATE_ONLY = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final MessageMapper messageMapper;
    private final TopicService groupService;
    private final ObjectMapper mapper;

    public List<ContextMessage> recentMessages(
        Long actor, Long projectId, Long topicId, Integer limit) {
        groupService.requireTopicMember(projectId, topicId, actor);
        int size = Math.min(Math.max(limit == null ? 50 : limit, 1), 200);
        List<MessageEntity> newest =
            new ArrayList<>(
                messageMapper.selectList(
                    Wrappers.<MessageEntity>lambdaQuery()
                        .eq(MessageEntity::getTopicId, topicId)
                        .orderByDesc(MessageEntity::getSequenceNo)
                        .last("limit " + size)));
        Collections.reverse(newest);
        return newest.stream().map(this::toContextMessage).toList();
    }

    /**
     * 在指定项目Topic内按关键字和/或创建时间范围检索历史聊天记录。
     * Skill 与 Memory 不属于聊天检索范围。多取一条判定是否还有更多命中，
     * 返回不超过有界 limit 的 messages 与 truncated。
     */
    public SearchResult searchChatHistory(
        Long actor,
        Long projectId,
        Long topicId,
        String query,
        String startTime,
        String endTime,
        Integer limit) {
        groupService.requireTopicMember(projectId, topicId, actor);
        String normalizedQuery = query == null || query.isBlank() ? null : query.trim();
        ParsedTime start = parseTime(startTime, "startTime");
        ParsedTime end = parseTime(endTime, "endTime");
        if (normalizedQuery == null && start == null && end == null) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST,
                "CHAT_SEARCH_QUERY_REQUIRED",
                "聊天检索关键词或时间范围不能为空");
        }
        SearchWindow window = searchWindow(start, end);
        boolean fullText = normalizedQuery != null && suitableForFullText(normalizedQuery);
        String likePattern =
            normalizedQuery == null || fullText ? null : likePattern(normalizedQuery);
        int count = Math.min(Math.max(limit == null ? 10 : limit, 1), 50);
        List<ContextMessage> found =
            messageMapper
                .searchByQuery(
                    projectId,
                    List.of(topicId),
                    normalizedQuery,
                    fullText,
                    likePattern,
                    window.startAt(),
                    window.endAt(),
                    window.endInclusive(),
                    count + 1)
                .stream()
                .map(this::toContextMessage)
                .toList();
        return new SearchResult(found.subList(0, Math.min(count, found.size())), found.size() > count);
    }

    private ParsedTime parseTime(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            if (DATE_ONLY.matcher(text).matches()) {
                return new ParsedTime(
                    LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE).atStartOfDay(), true);
            }
            LocalDateTime utc =
                OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .withOffsetSameInstant(ZoneOffset.UTC)
                    .toLocalDateTime();
            return new ParsedTime(utc, false);
        } catch (DateTimeParseException exception) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST,
                "CHAT_SEARCH_TIME_INVALID",
                field + " 必须是 ISO-8601 UTC 时间或 YYYY-MM-DD 日期");
        }
    }

    private SearchWindow searchWindow(ParsedTime start, ParsedTime end) {
        LocalDateTime startAt = start == null ? null : start.value();
        LocalDateTime endAt = null;
        boolean endInclusive = false;
        if (end != null) {
            if (end.dateOnly()) {
                endAt = end.value().plusDays(1);
            } else {
                endAt = end.value();
                endInclusive = true;
            }
        }
        if (startAt != null && endAt != null) {
            boolean invalid =
                endInclusive ? startAt.isAfter(endAt) : !startAt.isBefore(endAt);
            if (invalid) {
                throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "CHAT_SEARCH_TIME_RANGE_INVALID",
                    "startTime 不能晚于 endTime");
            }
        }
        return new SearchWindow(startAt, endAt, endInclusive);
    }

    /**
     * ngram 适合连续字母文本；单字符、数字代码和含符号的精确片段回退到 LIKE。
     */
    private static boolean suitableForFullText(String query) {
        boolean sawLetter = false;
        int tokenLength = 0;
        for (int offset = 0; offset < query.length(); ) {
            int codePoint = query.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isLetter(codePoint)) {
                sawLetter = true;
                tokenLength++;
            } else if (Character.isWhitespace(codePoint)) {
                if (tokenLength == 1) {
                    return false;
                }
                tokenLength = 0;
            } else {
                return false;
            }
        }
        return sawLetter && tokenLength >= 2;
    }

    private static String likePattern(String query) {
        String escaped =
            query.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + escaped + "%";
    }

    private record ParsedTime(LocalDateTime value, boolean dateOnly) {}

    private record SearchWindow(
        LocalDateTime startAt, LocalDateTime endAt, boolean endInclusive) {}

    /** 模型可见的检索结果：messages 已按调用方的有界 limit 裁剪。 */
    public record SearchResult(List<ContextMessage> messages, boolean truncated) { }

    public ContextMessage readChatMessage(
        Long actor, Long projectId, Long topicId, Long messageId) {
        groupService.requireTopicMember(projectId, topicId, actor);
        MessageEntity message = messageMapper.selectById(messageId);
        if (message == null || !topicId.equals(message.getTopicId()))
            throw new ApiException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "消息不存在或无权访问");
        return toContextMessage(message);
    }

    private String senderType(MessageEntity m) {
        return m.getSenderType();
    }

    private String senderId(MessageEntity m) {
        if ("AGENT".equals(m.getSenderType())) {
            return m.getSenderAgentId() == null ? null : m.getSenderAgentId().toString();
        }
        return m.getAuthorUserId() == null ? null : m.getAuthorUserId().toString();
    }

    /**
     * 提取文本或代码正文；附件仅保留 ID、名称、媒体类型和声明大小供按需读取。
     */
    private ContextMessage toContextMessage(MessageEntity m) {
        Map<?, ?> content = parseContent(m);
        String type = m.getMessageType();
        String text =
            "IMAGE".equals(type) || "FILE".equals(type)
                ? ""
                : Objects.toString(content.get("CODE".equals(type) ? "code" : "text"), "");
        String attachmentId = stringField(content, "attachmentId");
        ContextMessage message =
            new ContextMessage(
                m.getSequenceNo(),
                type,
                senderType(m),
                senderId(m),
                text,
                attachmentId,
                stringField(content, "name"),
                stringField(content, "mediaType"),
                sizeField(content));
        message.setId(m.getId() == null ? null : m.getId().toString());
        message.setReplyToId(
            m.getReplyToMessageId() == null ? null : m.getReplyToMessageId().toString());
        return message;
    }

    /**
     * 附件大小来自客户端消息内容，只用于展示。
     */
    private Long sizeField(Map<?, ?> content) {
        return content.get("size") instanceof Number size ? size.longValue() : null;
    }

    /**
     * 解析 content JSON；正文损坏时带上消息 ID 抛出，避免把空内容当作正常消息。
     */
    private Map<?, ?> parseContent(MessageEntity message) {
        String contentJson = message.getContent();
        if (contentJson == null || contentJson.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(contentJson, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("消息内容解析失败, messageId=" + message.getId(), e);
        }
    }

    /**
     * 取 content 字段的字符串值；缺失返回 null。
     */
    private String stringField(Map<?, ?> content, String key) {
        Object value = content.get(key);
        return value == null ? null : value.toString();
    }
}
