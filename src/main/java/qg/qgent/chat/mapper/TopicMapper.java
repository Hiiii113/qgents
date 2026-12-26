package qg.qgent.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.mapper.view.TopicMemberCountRow;

import java.util.List;

@Mapper
public interface TopicMapper extends BaseMapper<TopicEntity> {
    List<Long> selectUserIds(@Param("topicId") Long topicId);

    List<TopicEntity> listVisibleByProject(@Param("projectId") Long projectId, @Param("userId") Long userId);

    List<TopicMemberCountRow> countMembersByTopicIds(@Param("topicIds") List<Long> topicIds);
}
