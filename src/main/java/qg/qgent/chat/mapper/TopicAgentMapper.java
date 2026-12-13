package qg.qgent.chat.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.chat.mapper.view.TopicAgentRow;

import java.util.List;

/**
 * Topic 内 Agent 成员；Agent 入群后自动接受邀请，无需额外状态。
 */
@Mapper
public interface TopicAgentMapper {

    int insertAgent(@Param("topicId") Long topicId, @Param("agentId") Long agentId);

    List<TopicAgentRow> selectAgents(@Param("topicId") Long topicId);

    List<Long> selectAgentIds(@Param("topicId") Long topicId);

    List<Long> selectTopicIds(@Param("agentId") Long agentId);

    Long countAgents(@Param("topicId") Long topicId);
}
