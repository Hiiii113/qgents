package qg.qgent.harness.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
    default AgentPlanEntity selectByTopicAndAgent(Long topicId, Long agentId) {
        return selectOne(Wrappers.<AgentPlanEntity>lambdaQuery()
            .eq(AgentPlanEntity::getTopicId, topicId)
            .eq(AgentPlanEntity::getAgentId, agentId));
    }

    /**
     * 读取指定会话内全部 Agent 的当前计划，按最近更新时间倒序。
     */
    default List<AgentPlanEntity> selectByProjectAndTopic(Long projectId, Long topicId) {
        return selectList(Wrappers.<AgentPlanEntity>lambdaQuery()
            .eq(AgentPlanEntity::getProjectId, projectId)
            .eq(AgentPlanEntity::getTopicId, topicId)
            .orderByDesc(AgentPlanEntity::getUpdatedAt, AgentPlanEntity::getId));
    }
}
