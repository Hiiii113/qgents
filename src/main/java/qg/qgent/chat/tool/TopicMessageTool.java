package qg.qgent.chat.tool;

import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 根运行在当前 Topic 内主动公开发言的工具，可多次调用并提及当前 Topic 成员。
 */
public final class TopicMessageTool {
    private final MessageService messages;
    private final Supplier<List<TopicMemberResponse>> topicMembers;
    private final Long actorId;
    private final Long topicId;
    private final Long agentId;

    public TopicMessageTool(
        MessageService messages,
        Supplier<List<TopicMemberResponse>> topicMembers,
        Long actorId,
        Long topicId,
        Long agentId) {
        this.messages = messages;
        this.topicMembers = topicMembers;
        this.actorId = actorId;
        this.topicId = topicId;
        this.agentId = agentId;
    }

    public record MentionTarget(
        @ToolParam(description = "成员类型：USER 或 AGENT") String type,
        @ToolParam(description = "成员 ID（来自当前 Topic 成员列表）") String id) {}

    @Tool(
        name = "send_topic_message",
        description =
            "在当前 Topic 公开发送一条完整消息并可选提及当前 Topic 的人类成员或其他 Agent，发送后继续当前运行；大型任务开始时可不传 mentions 发送简短概述，不触发其他 Agent。不用于私聊或子 Agent。")
    public ToolResult sendTopicMessage(
        @ToolParam(description = "要公开展示的消息正文") String text,
        @ToolParam(description = "可选提及的当前 Topic 成员列表；未提供时不触发任何人或 Agent", required = false)
            List<MentionTarget> mentions) {
        if (text == null || text.isBlank()) {
            return ToolResult.error("INVALID_ARGUMENT", "消息内容不能为空");
        }
        return ToolErrors.call("TOPIC_MESSAGE_FAILED", "发送 Topic 消息失败", () -> {
            List<Mention> validated = List.of();
            if (mentions != null && !mentions.isEmpty()) {
                List<TopicMemberResponse> members = topicMembers.get();
                Set<String> allowed =
                    members == null
                        ? Set.of()
                        : members.stream()
                            .filter(m -> m.getMemberType() != null && m.getId() != null)
                            .map(m -> key(m.getMemberType(), m.getId()))
                            .collect(Collectors.toSet());
                Map<String, Mention> deduped = new LinkedHashMap<>();
                for (MentionTarget target : mentions) {
                    if (target == null || target.type() == null || target.id() == null) {
                        return ToolResult.error("INVALID_ARGUMENT", "提及成员缺少 type 或 id");
                    }
                    String normalizedType = target.type().trim().toUpperCase(Locale.ROOT);
                    if (!"USER".equals(normalizedType) && !"AGENT".equals(normalizedType)) {
                        return ToolResult.error("INVALID_ARGUMENT", "提及成员 type 必须是 USER 或 AGENT");
                    }
                    Long parsedId;
                    try {
                        parsedId = Long.valueOf(target.id().trim());
                    } catch (NumberFormatException exception) {
                        return ToolResult.error("INVALID_ARGUMENT", "提及成员 id 无效");
                    }
                    String memberKey = key(normalizedType, parsedId.toString());
                    if (!allowed.contains(memberKey)) {
                        return ToolResult.error("MENTION_NOT_IN_TOPIC", "只能提及当前 Topic 的成员");
                    }
                    Mention mention = new Mention();
                    mention.setType(normalizedType);
                    mention.setId(parsedId);
                    deduped.putIfAbsent(memberKey, mention);
                }
                validated = new ArrayList<>(deduped.values());
            }
            MessageSendRequest request = new MessageSendRequest();
            request.setType("TEXT");
            request.setContent(Map.of("text", text.trim()));
            request.setMentions(validated);
            MessageResponse sent = messages.sendAsAgent(agentId, topicId, actorId, request);
            ToolResult result = ToolResult.ok();
            if (sent != null) {
                result.put("messageId", sent.getId());
                result.put("sequence", sent.getSequence());
            }
            return result;
        });
    }

    private static String key(String type, String id) {
        return type.trim().toUpperCase(Locale.ROOT) + ":" + id.trim();
    }
}
