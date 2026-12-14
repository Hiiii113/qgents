package qg.qgent.harness.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一次工具调用：运行结束后仍留在库里，供聊天回看工具列表与参数、结果。
 */
@Data
@TableName("agent_run_tools")
public class AgentRunToolEntity {
    public static final String STATE_RUNNING = "running";
    public static final String STATE_OK = "ok";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_DONE = "done";
    public static final String STATE_CANCELLED = "cancelled";
    public static final String STATE_INTERRUPTED = "interrupted";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long runId;
    private String toolCallId;
    private String tool;
    private Integer round;
    // running/ok/failed/done/cancelled/interrupted
    private String state;
    private String errorCode;
    private String input;
    private String output;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
}
