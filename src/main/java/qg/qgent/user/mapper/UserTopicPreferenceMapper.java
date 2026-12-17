package qg.qgent.user.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 用户 × 群置顶偏好数据访问（表 user_topic_preference）。
 */
@Mapper
public interface UserTopicPreferenceMapper {

    /**
     * 设置 / 取消某用户对某群的置顶状态。
     */
    void upsertPin(
        @Param("userId") Long userId,
        @Param("topicId") Long topicId,
        @Param("pinned") boolean pinned);

    /**
     * 批量取某用户在一组群中的置顶Topic ID（仅 pinned = true 者），一次 IN 查询避免 N+1。
     */
    List<Long> selectPinnedTopicIds(
        @Param("userId") Long userId, @Param("topicIds") List<Long> topicIds);

    /**
     * 删除指定 Topic 的全部用户置顶偏好，供团队解散时清理关联记录。
     */
    int deleteByTopicIds(@Param("topicIds") List<Long> topicIds);
}
