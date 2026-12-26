package qg.qgent.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.view.TopicLatestSequenceRow;
import qg.qgent.chat.mapper.view.TopicLatestMessageRow;
import qg.qgent.chat.mapper.view.TopicUnreadRow;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Topic 消息数据访问。
 */
@Mapper
public interface MessageMapper extends BaseMapper<MessageEntity> {

    /**
     * 计算Topic 内下一个单调递增消息序号。
     * <p>
     * 调用方必须在事务内先持有会话行锁（topics FOR UPDATE），避免并发重号。
     *
     * @param topicId 项目Topic ID
     * @return 下一个序号（当前最大值 + 1，空会话为 1）
     */
    Long nextSequence(@Param("topicId") Long topicId);

    String selectDefaultTopicUserText(
        @Param("projectId") Long projectId, @Param("messageId") Long messageId, @Param("userId") Long userId);

    MessageEntity selectByClientMessageId(
        @Param("topicId") Long topicId, @Param("clientMessageId") String clientMessageId);

    List<MessageEntity> selectPageBeforeSequence(
        @Param("topicId") Long topicId,
        @Param("beforeSequence") Long beforeSequence,
        @Param("limit") int limit);

    /**
     * 批量查询指定 Topic 的最新消息序号；topicIds 非空，没有消息的 Topic 不返回。
     */
    List<TopicLatestSequenceRow> selectLatestSequencesByTopicIds(
        @Param("topicIds") List<Long> topicIds);

    /**
     * 按Topic 内消息序号拉取增量消息，返回严格升序结果。
     * 调用方必须先完成项目Topic成员权限校验；sequence_no 是服务端分配的可靠游标。
     */
    List<MessageEntity> selectAfterSequence(
        @Param("topicId") Long topicId,
        @Param("afterSequence") long afterSequence,
        @Param("limit") int limit);

    /**
     * 批量查询指定会话的最新一条消息摘要。调用方必须先完成项目与Topic 成员权限校验。
     *
     * @param topicIds 已确认可见的Topic ID
     * @return 每个有消息的会话的最新消息摘要
     */
    List<TopicLatestMessageRow> selectLatestByTopicIds(@Param("topicIds") List<Long> topicIds);

    /**
     * 按关键字和/或创建时间检索项目内 Topic 消息。
     * <p>
     * 仅检索当前项目下、调用方已完成访问校验的会话；关键字匹配生成的可检索文本，
     * {@code fullText=false} 时用已转义的 {@code likePattern} 做精确子串匹配。
     * 时间范围使用 UTC：{@code startAt} 闭区间；{@code endAt} 按 {@code endInclusive} 决定闭/开区间。
     */
    List<MessageEntity> searchByQuery(
        @Param("projectId") Long projectId,
        @Param("topicIds") List<Long> topicIds,
        @Param("query") String query,
        @Param("fullText") boolean fullText,
        @Param("likePattern") String likePattern,
        @Param("startAt") LocalDateTime startAt,
        @Param("endAt") LocalDateTime endAt,
        @Param("endInclusive") boolean endInclusive,
        @Param("limit") int limit);

    /**
     * 批量计算指定可见会话的未读消息数（排除本人消息）。
     * <p>已读游标通过 LEFT JOIN 一次关联，避免对每条消息执行相关子查询。</p>
     *
     * @param topicIds 已确认可见的Topic ID
     * @param userId   当前用户 ID
     * @return Topic ID → 未读数，仅返回未读数大于 0 的 Topic
     */
    List<TopicUnreadRow> countUnreadByTopicIds(
        @Param("topicIds") List<Long> topicIds, @Param("userId") Long userId);

    /**
     * 统计当前用户在指定可见Topic 内「@ 我」的未读消息数（排除本人消息）。
     * mentions 为 JSON 数组（如 {@code [{"type":"USER","id":"..."}]}），用 JSON_CONTAINS 匹配
     * {@code {"type":"USER","id":当前用户}}；未读 = sequence_no 大于已读游标。
     * <p>
     * 注意：mentions 里存的 id 是十进制字符串，而 {@code userId} 是数值参数；JSON_CONTAINS
     * 不会在字符串与数值之间隐式匹配，因此 JSON 匹配必须使用独立传入的字符串参数 {@code userIdText}。
     *
     * @param topicIds   已确认可见的Topic ID
     * @param userId     当前用户 ID（用于游标/发送者比较）
     * @param userIdText 当前用户 ID 的字符串形式（JSON 匹配用）
     * @return Topic ID → @ 我的未读消息数
     */
    List<TopicUnreadRow> countMentionUnreadByTopicIds(
        @Param("topicIds") List<Long> topicIds,
        @Param("userId") Long userId,
        @Param("userIdText") String userIdText);
}
