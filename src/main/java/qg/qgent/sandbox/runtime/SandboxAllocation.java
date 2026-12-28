package qg.qgent.sandbox.runtime;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * 运行时维护的沙箱分配状态。
 * runtimeHandle 和实际路径属于 Sandbox 内部信息，不得出现在外部响应中。
 */
@Data
@AllArgsConstructor
public class SandboxAllocation {
    public static final String DRAIN_FAILED = "DRAIN_FAILED";

    // 沙箱唯一编号。
    private UUID id;
    // 首次创建 Sandbox 的根运行编号。当前持有者由工作区写租约记录。
    private Long agentRunId;
    // 控制层提供的不透明 Workspace 存储键。
    private String workspaceStorageKey;
    // 创建容器时选择的镜像配置名称。
    private String imageProfile;
    // Sandbox 尚可使用，或在收尾失败后等待回收。
    private volatile String status;
    // 实际运行时种类，例如 FAKE 或 DOCKER。
    private String runtimeKind;
    // 沙箱创建时间，使用 UTC。
    private Instant createdAt;
    // 最近一次活动时间，使用 UTC。
    private volatile Instant lastActiveAt;
    // 当前空闲租约到期时间，使用 UTC。
    private volatile Instant expiresAt;
    // 不可延长的最大生命周期终点，使用 UTC。
    private Instant maxExpiresAt;
    // 单次命令允许使用的最大执行时间。
    private Duration executionTimeout;
    // 底层运行时资源句柄；Docker 实现中为容器编号。
    private String runtimeHandle;
}
