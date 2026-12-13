package qg.qgent.eval;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import qg.qgent.harness.entity.AgentRunToolEntity;

/**
 * 评测工具调用统计，口径沿用 #59：
 * 成功率 = 明确成功数 / (明确成功数 + 明确失败数)；无已判定样本时返回 null；
 * 缺少结束时间的调用不按 0ms 计入耗时；多轮与子 Agent 按 (runId, toolCallId) 去重。
 */
public final class EvalToolStats {

    private EvalToolStats() {}

    public record ToolStat(
        String tool,
        int total,
        int succeeded,
        int failed,
        int undetermined,
        Double successRate,
        Long totalDurationMs,
        Double avgDurationMs,
        int durationSamples) {}

    public record ToolSummary(
        int total,
        int succeeded,
        int failed,
        int undetermined,
        Double successRate,
        List<ToolStat> byTool) {
        public static final ToolSummary EMPTY = new ToolSummary(0, 0, 0, 0, null, List.of());
    }

    public static List<AgentRunToolEntity> deduplicate(Collection<AgentRunToolEntity> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        Map<String, AgentRunToolEntity> unique = new LinkedHashMap<>();
        int anonIndex = 0;
        for (AgentRunToolEntity entity : tools) {
            if (entity == null) {
                continue;
            }
            String key;
            if (entity.getRunId() != null && entity.getToolCallId() != null && !entity.getToolCallId().isBlank()) {
                key = entity.getRunId() + ":" + entity.getToolCallId();
            } else if (entity.getId() != null) {
                key = "id:" + entity.getId();
            } else {
                key = "anon:" + (++anonIndex);
            }
            unique.putIfAbsent(key, entity);
        }
        return new ArrayList<>(unique.values());
    }

    public static ToolSummary summarize(Collection<AgentRunToolEntity> tools) {
        List<AgentRunToolEntity> unique = deduplicate(tools);
        if (unique.isEmpty()) {
            return ToolSummary.EMPTY;
        }
        Map<String, MutableStat> byTool = new TreeMap<>();
        int totalSucceeded = 0;
        int totalFailed = 0;
        int totalUndetermined = 0;

        for (AgentRunToolEntity row : unique) {
            String toolName =
                row.getTool() == null || row.getTool().isBlank() ? "unknown" : row.getTool();
            MutableStat acc = byTool.computeIfAbsent(toolName, ignored -> new MutableStat());
            acc.total++;
            String state = row.getState() == null ? "" : row.getState().trim().toLowerCase(Locale.ROOT);
            switch (state) {
                case "ok" -> {
                    acc.succeeded++;
                    totalSucceeded++;
                }
                case "failed" -> {
                    acc.failed++;
                    totalFailed++;
                }
                default -> {
                    // done / unknown / running / cancelled / interrupted 等未明确成功或失败的状态记为未判定
                    acc.undetermined++;
                    totalUndetermined++;
                }
            }
            if (row.getStartedAt() != null && row.getFinishedAt() != null) {
                long ms = Math.max(0L, Duration.between(row.getStartedAt(), row.getFinishedAt()).toMillis());
                acc.totalDurationMs += ms;
                acc.durationSamples++;
            }
        }

        List<ToolStat> stats = new ArrayList<>(byTool.size());
        for (Map.Entry<String, MutableStat> entry : byTool.entrySet()) {
            MutableStat acc = entry.getValue();
            int decided = acc.succeeded + acc.failed;
            Double rate = decided == 0 ? null : (double) acc.succeeded / decided;
            Long durSum = acc.durationSamples == 0 ? null : acc.totalDurationMs;
            Double durAvg =
                acc.durationSamples == 0 ? null : (double) acc.totalDurationMs / acc.durationSamples;
            stats.add(
                new ToolStat(
                    entry.getKey(),
                    acc.total,
                    acc.succeeded,
                    acc.failed,
                    acc.undetermined,
                    rate,
                    durSum,
                    durAvg,
                    acc.durationSamples));
        }

        int totalDecided = totalSucceeded + totalFailed;
        Double overallRate = totalDecided == 0 ? null : (double) totalSucceeded / totalDecided;
        return new ToolSummary(
            unique.size(), totalSucceeded, totalFailed, totalUndetermined, overallRate, List.copyOf(stats));
    }

    private static final class MutableStat {
        int total;
        int succeeded;
        int failed;
        int undetermined;
        long totalDurationMs;
        int durationSamples;
    }
}
