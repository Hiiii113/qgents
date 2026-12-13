package qg.qgent.harness.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话内每个 Agent 唯一持久化的当前计划；空清单合法，覆盖即生效。
 */
@Data
@TableName("agent_plans")
public class AgentPlanEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    private Long projectId;
    private Long topicId;
    private Long agentId;
    private String stepsJson;
    private Long revision;
    private LocalDateTime updatedAt;
}
