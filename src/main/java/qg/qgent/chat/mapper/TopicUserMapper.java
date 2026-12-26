package qg.qgent.chat.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.chat.mapper.view.TopicMemberRow;

import java.util.List;

/**
 * 受限 Topic的用户成员；默认 Topic仍直接使用项目成员。
 */
@Mapper
public interface TopicUserMapper {
    int insertUser(@Param("topicId") Long topicId, @Param("userId") Long userId);

    List<TopicMemberRow> selectMembers(@Param("topicId") Long topicId);

    List<Long> selectUserIds(@Param("topicId") Long topicId);
}
