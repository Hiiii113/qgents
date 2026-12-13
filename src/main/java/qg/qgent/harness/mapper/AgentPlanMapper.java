package qg.qgent.harness.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.harness.entity.AgentPlanEntity;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AgentPlanMapper extends BaseMapper<AgentPlanEntity> {

    /**
     * 按 (topic_id, agent_id) 原子替换计划清单并递增 revision。
     */
    void upsert(
        @Param("projectId") Long projectId,
        @Param("topicId") Long topicId,
        @Param("agentId") Long agentId,
        @Param("stepsJson") String stepsJson,
        @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * 读取指定会话内指定 Agent 的当前计划。
     */
    AgentPlanEntity selectByTopicAndAgent(
        @Param("topicId") Long topicId,
        @Param("agentId") Long agentId);

    /**
     * 读取指定会话内全部 Agent 的当前计划，按最近更新时间倒序。
     */
    List<AgentPlanEntity> selectByProjectAndTopic(
        @Param("projectId") Long projectId,
        @Param("topicId") Long topicId);
}
