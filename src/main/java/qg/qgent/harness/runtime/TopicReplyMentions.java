package qg.qgent.harness.runtime;

import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.TopicMemberResponse;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析并校验最终回复中的显式结构化提及 {@code <@USER:id>} / {@code <@AGENT:id>}。
 * <p>
 * 只匹配当前 Topic 的有效成员，忽略普通 @ 文本和代码块/行内代码中的片段；
 * 命中后将正文替换为可展示的 {@code @成员名}，并输出去重后的结构化 {@link Mention} 列表。
 */
final class TopicReplyMentions {
    private static final Pattern TOKEN =
        Pattern.compile("(?s)(```.*?```|`[^`\n]+`)|<@(USER|AGENT):(\\d+)>");

    private TopicReplyMentions() {}

    record Resolved(String text, List<Mention> mentions) {}

    static Resolved resolve(String rawText, List<TopicMemberResponse> members) {
        if (rawText == null || rawText.isEmpty() || !rawText.contains("<@")
            || members == null || members.isEmpty()) {
            return new Resolved(rawText, List.of());
        }
        Map<String, TopicMemberResponse> byKey = new HashMap<>();
        for (TopicMemberResponse member : members) {
            if (member == null || member.getMemberType() == null || member.getId() == null) {
                continue;
            }
            byKey.put(key(member.getMemberType(), member.getId()), member);
        }
        if (byKey.isEmpty()) {
            return new Resolved(rawText, List.of());
        }
        Matcher matcher = TOKEN.matcher(rawText);
        StringBuilder rendered = new StringBuilder();
        Map<String, Mention> deduped = new LinkedHashMap<>();
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            String type = matcher.group(2);
            String id = matcher.group(3);
            String memberKey = key(type, id);
            TopicMemberResponse member = byKey.get(memberKey);
            if (member == null) {
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            Long parsedId;
            try {
                parsedId = Long.valueOf(id);
            } catch (NumberFormatException ignored) {
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(matcher.group(0)));
                continue;
            }
            String label =
                member.getDisplayName() != null && !member.getDisplayName().isBlank()
                    ? member.getDisplayName().trim()
                    : id;
            matcher.appendReplacement(rendered, Matcher.quoteReplacement("@" + label));
            deduped.computeIfAbsent(
                memberKey,
                ignored -> {
                    Mention mention = new Mention();
                    mention.setType(type);
                    mention.setId(parsedId);
                    return mention;
                });
        }
        matcher.appendTail(rendered);
        return new Resolved(rendered.toString(), List.copyOf(deduped.values()));
    }

    private static String key(String type, String id) {
        return type.trim().toUpperCase(Locale.ROOT) + ":" + id.trim();
    }
}
