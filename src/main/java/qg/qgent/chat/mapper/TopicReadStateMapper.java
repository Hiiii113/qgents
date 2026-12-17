package qg.qgent.chat.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * Topic 成员已读游标数据访问（表 topic_read_state）。
 */
@Mapper
public interface TopicReadStateMapper {

    /**
     * 推进某用户在某群的已读游标，只前进不后退：目标游标小于当前值时忽略。
     * <p>
     * 采用 MySQL {@code INSERT ... ON DUPLICATE KEY UPDATE} 并用 {@code GREATEST} 保证单调不减，
     * 天然满足幂等（重复调用无副作用）。调用方需已校验项目/群归属。
     *
     * @param userId  用户 ID
     * @param topicId 项目Topic ID
     * @param seq     目标已读游标（Topic 内消息序号）
     */
    void upsertSequence(
        @Param("userId") Long userId, @Param("topicId") Long topicId, @Param("seq") Long seq);

    /**
     * 删除指定 Topic 的全部用户已读游标，供团队解散时清理非级联外键引用。
     */
    int deleteByTopicIds(@Param("topicIds") List<Long> topicIds);
}
