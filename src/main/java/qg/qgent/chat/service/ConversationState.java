package qg.qgent.chat.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.chat.dto.TopicLatestMessage;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicReadStateMapper;
import qg.qgent.chat.mapper.view.TopicLatestMessageRow;
import qg.qgent.chat.mapper.view.TopicUnreadRow;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Shared message state. Callers authorize access to the conversation before using it. */
@Component
@RequiredArgsConstructor
public class ConversationState {
    private final MessageMapper messages;
    private final TopicReadStateMapper readState;

    Map<Long, Summary> summaries(List<Long> topicIds, Long userId) {
        if (topicIds.isEmpty()) return Map.of();
        var latest = messages.selectLatestByTopicIds(topicIds).stream()
            .collect(Collectors.toMap(TopicLatestMessageRow::getTopicId,
                row -> new TopicLatestMessage(row.getSenderName(), row.getText(), row.getMessageType())));
        var unread = messages.countUnreadByTopicIds(topicIds, userId).stream()
            .collect(Collectors.toMap(TopicUnreadRow::getTopicId, TopicUnreadRow::getUnread));
        return topicIds.stream().collect(Collectors.toMap(id -> id,
            id -> new Summary(latest.get(id), unread.getOrDefault(id, 0L))));
    }

    record Summary(TopicLatestMessage latestMessage, long unreadCount) {}

    long advanceRead(Long userId, Long topicId) {
        Long next = messages.nextSequence(topicId);
        long latest = next == null || next <= 1 ? 0L : next - 1;
        readState.upsertSequence(userId, topicId, latest);
        return latest;
    }

    static LocalDateTime activity(TopicEntity topic) {
        return topic.getLastMessageAt() == null ? topic.getCreatedAt() : topic.getLastMessageAt();
    }
}
