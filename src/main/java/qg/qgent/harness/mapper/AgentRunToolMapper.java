package qg.qgent.harness.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.harness.entity.AgentRunToolEntity;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Mapper
public interface AgentRunToolMapper extends BaseMapper<AgentRunToolEntity> {

    /**
     * 工具结束时结算状态、稳定错误码与结果；开始行已由 {@code insert} 写入。
     */
    void finish(
        @Param("runId") Long runId,
        @Param("toolCallId") String toolCallId,
        @Param("state") String state,
        @Param("errorCode") String errorCode,
        @Param("output") String output,
        @Param("finishedAt") LocalDateTime finishedAt);

    /**
     * 一次取回多个运行的工具明细，按写入顺序即工具开始顺序返回。
     */
    List<AgentRunToolEntity> byRunIds(@Param("runIds") Collection<Long> runIds);

    /**
     * 运行取消收尾时，将同一运行仍停留运行中的工具步骤结算为取消。
     */
    int cancelRunningByRunId(
        @Param("runId") Long runId, @Param("finishedAt") LocalDateTime finishedAt);

    /**
     * 服务重启恢复中断运行时，将上一进程遗留的运行中工具步骤标记为中断；不伪造结束时间。
     */
    int markInterruptedRunning();
}
