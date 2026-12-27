package qg.qgent.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.view.TopicMemberCountRow;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface TopicMapper extends BaseMapper<TopicEntity> {
    TopicEntity selectByIdForUpdate(@Param("topicId") Long topicId);

    int updateLastMessageAt(
        @Param("topicId") Long topicId, @Param("lastMessageAt") LocalDateTime lastMessageAt);

    List<TopicEntity> selectTopicsForMemoryScan(
        @Param("afterTopicId") Long afterTopicId, @Param("limit") int limit);

    List<Long> selectVisibleUserIds(@Param("topicId") Long topicId);

    List<TopicEntity> listVisibleByProject(@Param("projectId") Long projectId, @Param("userId") Long userId);

    List<TopicMemberCountRow> countMembersByTopicIds(@Param("topicIds") List<Long> topicIds);
}
