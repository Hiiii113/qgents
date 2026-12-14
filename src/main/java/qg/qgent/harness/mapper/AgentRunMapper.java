package qg.qgent.harness.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.harness.entity.AgentRunEntity;

import java.util.Collection;
import java.util.List;

@Mapper
public interface AgentRunMapper extends BaseMapper<AgentRunEntity> {

    /**
     * 查询会话内最近的根运行；activeOnly 为 true 时仅返回 RUNNING/CANCELLING。
     */
    List<AgentRunEntity> selectRecentRoots(
        @Param("projectId") Long projectId,
        @Param("topicId") Long topicId,
        @Param("activeOnly") boolean activeOnly,
        @Param("limit") int limit);

    /**
     * 批量查询多个根运行派生的子运行，按创建顺序返回。
     */
    default List<AgentRunEntity> selectChildrenByParentIds(Collection<Long> parentRunIds) {
        return selectList(Wrappers.<AgentRunEntity>lambdaQuery()
            .in(AgentRunEntity::getParentRunId, parentRunIds)
            .orderByAsc(AgentRunEntity::getId));
    }
}
