package qg.qgent.chat.tool;

import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.service.MessageService;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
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
        @ToolParam(description = "Member type: USER or AGENT") String type,
        @ToolParam(description = "Member ID from the current Topic member list") String id) {}

    @Tool(
        name = "send_topic_message",
        description =
            "Send a public message to the current Topic and optionally mention current Topic members, then continue running. "
                + "For complex tasks, you may send a brief upfront overview without mentions. Not for direct chats or subagents.")
    public ToolOutput sendTopicMessage(
        @ToolParam(description = "Public message text") String text,
        @ToolParam(description = "Optional current Topic members to mention; omit to notify no one", required = false)
            List<MentionTarget> mentions) {
        if (text == null || text.isBlank()) {
            return ToolOutput.error("INVALID_ARGUMENT", "text must not be blank");
        }
        return ToolErrors.execute("TOPIC_MESSAGE_FAILED", "Failed to send Topic message", () -> {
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
                        return ToolOutput.error("INVALID_ARGUMENT", "Each mention requires type and id");
                    }
                    String normalizedType = target.type().trim().toUpperCase(Locale.ROOT);
                    if (!"USER".equals(normalizedType) && !"AGENT".equals(normalizedType)) {
                        return ToolOutput.error("INVALID_ARGUMENT", "Mention type must be USER or AGENT");
                    }
                    Long parsedId;
                    try {
                        parsedId = Long.valueOf(target.id().trim());
                    } catch (NumberFormatException exception) {
                        return ToolOutput.error("INVALID_ARGUMENT", "Invalid mention id");
                    }
                    String memberKey = key(normalizedType, parsedId.toString());
                    if (!allowed.contains(memberKey)) {
                        return ToolOutput.error(
                            "MENTION_NOT_IN_TOPIC", "Can only mention members of the current Topic");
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
            return ToolOutput.ok(formatSent("Sent topic message", sent));
        });
    }

    private static String formatSent(String prefix, MessageResponse sent) {
        if (sent == null) {
            return prefix + ".";
        }
        StringJoiner meta = new StringJoiner(", ");
        if (sent.getId() != null && !sent.getId().isBlank()) meta.add("messageId=" + sent.getId());
        if (sent.getSequence() != null) meta.add("seq=" + sent.getSequence());
        return meta.length() == 0 ? prefix + "." : prefix + " (" + meta + ").";
    }

    private static String key(String type, String id) {
        return type.trim().toUpperCase(Locale.ROOT) + ":" + id.trim();
    }
}
