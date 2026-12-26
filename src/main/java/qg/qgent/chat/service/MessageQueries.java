package qg.qgent.chat.service;

import org.springframework.http.HttpStatus;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.common.dto.KeysetPagination;
import qg.qgent.common.dto.PageInfo;
import qg.qgent.common.dto.PageSlice;
import qg.qgent.common.web.ApiException;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

final class MessageQueries {
    private final MessageMapper messageMapper;
    private final MessageViews views;

    MessageQueries(MessageMapper messageMapper, MessageViews views) {
        this.messageMapper = messageMapper;
        this.views = views;
    }

    PageSlice<MessageResponse> page(Long projectId, Long topicId, String cursor, int limit) {
        int pageSize = KeysetPagination.pageSize(limit);
        String scope = "topic-messages:" + topicId;
        Long before = KeysetPagination.decodeCursor(cursor, scope);
        List<MessageEntity> rows =
            messageMapper.selectPageBeforeSequence(topicId, before, pageSize + 1);
        Map<Long, MessageResponse> bySequence =
            views.assemble(rows, projectId).stream()
                .collect(Collectors.toMap(MessageResponse::sequence, Function.identity()));
        return KeysetPagination.keysetPage(
            rows,
            pageSize,
            scope,
            MessageEntity::getSequenceNo,
            row -> bySequence.get(row.getSequenceNo()));
    }

    PageSlice<MessageResponse> pageAfterSequence(
        Long projectId, Long topicId, long afterSequence, int limit) {
        if (afterSequence < 0) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST, "INVALID_MESSAGE_CURSOR", "afterSequence 必须为非负数");
        }
        int pageSize = KeysetPagination.pageSize(limit);
        List<MessageEntity> rows =
            messageMapper.selectAfterSequence(topicId, afterSequence, pageSize + 1);
        boolean hasMore = rows.size() > pageSize;
        List<MessageResponse> page =
            views.assemble(rows.stream().limit(pageSize).toList(), projectId);
        // 增量补拉的续读参数是消息序号，不使用游标
        String nextCursor = hasMore ? String.valueOf(page.getLast().sequence()) : null;
        return new PageSlice<>(page, new PageInfo(nextCursor, hasMore));
    }

    MessageResponse get(Long projectId, Long topicId, Long messageId) {
        MessageEntity message = messageMapper.selectById(messageId);
        if (message == null || !topicId.equals(message.getTopicId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "消息不存在或不属于该 Topic");
        }
        return views.assemble(List.of(message), projectId).getFirst();
    }
}
