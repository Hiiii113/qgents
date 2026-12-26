package qg.qgent.harness.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 一次 Agent 根运行的可展示快照：内存中的实时进度 + 数据库状态。
 */
public record AgentRunSnapshot(
    @Schema(description = "运行 ID")
    String runId,

    @Schema(description = "父运行 ID；根运行为空")
    String parentRunId,

    @Schema(description = "根运行 ID")
    String rootRunId,

    String projectId,
    String topicId,
    String agentId,
    String agentName,
    String agentAvatarUrl,
    String triggerMessageId,

    @Schema(description = "发起本次运行的用户 ID")
    String createdBy,

    @Schema(description = "当前请求用户是否拥有停止权限（发起人或项目管理员）")
    boolean canCancel,

    @Schema(description = "RUNNING/CANCELLING/CANCELLED/SUCCEEDED/FAILED")
    String status,

    @Schema(description = "失败分类；成功与取消为空")
    String failureCode,

    @Schema(description = "内存中当前模型轮次；不在本进程内存时为 0")
    int round,

    @Schema(description = "数据库已完成的模型调用数，仅收尾时累加")
    int rounds,

    @Schema(description = "累计 prompt token 数")
    long promptTokens,

    @Schema(description = "其中命中缓存的前缀 token 数")
    long cachedTokens,

    @Schema(description = "缓存命中率 = cachedTokens / promptTokens；无 prompt 用量时为 0")
    double cacheHitRate,

    @Schema(description = "运行状态版本号；每次 updated 单调 +1")
    long revision,

    @Schema(description = "当前实际活动文案；终态为空")
    String activity,

    @Schema(description = "本次根运行是否通过 update_plan 采用了非空计划")
    boolean planAdopted,

    @Schema(description = "本次采用的计划中当前处于执行中的步骤内容；未采用或无执行中步骤时为空")
    String currentPlanStep,

    @Schema(description = "本次采用的计划已完成步骤数；未采用时为 0")
    int planCompletedCount,

    @Schema(description = "本次采用的计划总步骤数；未采用时为 0")
    int planTotalCount,

    @Schema(description = "运行期间实际使用的工作区；未使用工作区或终态为空")
    RunWorkspace workspace,

    @Schema(description = "运行期间的执行步骤（含子 Agent 活动）；终态为空列表")
    List<ExecutionStep> steps,

    @Schema(description = "数据库中的最终结果文本")
    String result,

    String createdAt,
    String finishedAt) {
}
