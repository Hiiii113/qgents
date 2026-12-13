package qg.qgent.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import qg.qgent.eval.entity.EvalAttemptEntity;
import qg.qgent.eval.entity.EvalBatchEntity;

/**
 * 评测实体（eval_batches / eval_attempts）与报告/对比快照之间的无损双向转换。
 */
final class EvalAttemptCodec {
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {};
    private static final TypeReference<List<EvalReport.CriterionResult>> CRITERIA_LIST =
        new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<List<EvalToolStats.ToolStat>> TOOL_STATS_LIST =
        new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> CONFIG_MAP = new TypeReference<>() {};

    private EvalAttemptCodec() {}

    static EvalAttemptEntity toEntity(EvalReport.AttemptReport report, ObjectMapper json)
        throws IOException {
        EvalAttemptEntity entity = new EvalAttemptEntity();
        entity.setBatchId(report.batchId());
        entity.setExperimentName(report.experimentName());
        entity.setCaseId(report.caseId());
        entity.setCaseVersion(report.caseVersion());
        entity.setSuite(report.suite());
        entity.setAttemptNo(report.attempt());
        entity.setModel(report.model());
        entity.setCodeVersion(report.codeVersion());
        entity.setPromptVersion(report.promptVersion());
        entity.setToolVersion(report.toolVersion());
        entity.setRootRunId(report.rootRunId());
        entity.setRootRunIdsJson(json.writeValueAsString(report.rootRunIds() == null ? List.of() : report.rootRunIds()));
        entity.setRunStatus(report.runStatus());
        entity.setVerdict(report.verdict().name());
        entity.setFailureCategory(report.failureCategory());
        entity.setFailureSummary(report.failureSummary());
        entity.setFinalResponse(report.finalResponse());
        entity.setCriteriaPassed(report.criteriaPassed());
        entity.setCriteriaFailed(report.criteriaFailed());
        entity.setCriteriaNotRun(report.criteriaNotRun());
        entity.setCriteriaTotal(report.criteriaTotal());
        entity.setCriteriaPassRate(scaleDecimal(report.criteriaPassRate(), 6));
        entity.setCriteriaJson(json.writeValueAsString(report.criteria() == null ? List.of() : report.criteria()));
        entity.setEvidenceJson(json.writeValueAsString(report.evidence() == null ? List.of() : report.evidence()));
        entity.setEvidencePath(report.evidencePath());
        entity.setWallClockMs(report.wallClockMs());
        entity.setTtftMs(report.ttftMs());
        entity.setModelTimeMs(report.modelTimeMs());
        entity.setToolTimeMs(report.toolTimeMs());
        entity.setRounds(report.rounds());
        entity.setPromptTokens(report.promptTokens());
        entity.setCompletionTokens(report.completionTokens());
        entity.setReasoningTokens(report.reasoningTokens());
        entity.setCachedTokens(report.cachedTokens());
        entity.setCacheHitRate(scaleDecimal(report.cacheHitRate(), 6));
        entity.setEstimatedCost(scaleDecimal(report.estimatedCost(), 8));
        entity.setCurrency(report.currency());
        entity.setToolCalls(report.toolCalls());
        entity.setToolSucceeded(report.toolSucceeded());
        entity.setToolFailed(report.toolFailed());
        entity.setToolUndetermined(report.toolUndetermined());
        entity.setToolSuccessRate(scaleDecimal(report.toolSuccessRate(), 6));
        entity.setToolStatsJson(json.writeValueAsString(report.toolStats() == null ? List.of() : report.toolStats()));
        entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        return entity;
    }

    static EvalReport.AttemptReport fromEntity(
        EvalAttemptEntity entity, String baseUrl, ObjectMapper json) throws IOException {
        List<Long> rootRunIds =
            entity.getRootRunIdsJson() == null || entity.getRootRunIdsJson().isBlank()
                ? List.of()
                : json.readValue(entity.getRootRunIdsJson(), LONG_LIST);
        List<EvalReport.CriterionResult> criteria =
            entity.getCriteriaJson() == null || entity.getCriteriaJson().isBlank()
                ? List.of()
                : json.readValue(entity.getCriteriaJson(), CRITERIA_LIST);
        List<String> evidence =
            entity.getEvidenceJson() == null || entity.getEvidenceJson().isBlank()
                ? List.of()
                : json.readValue(entity.getEvidenceJson(), STRING_LIST);
        List<EvalToolStats.ToolStat> toolStats =
            entity.getToolStatsJson() == null || entity.getToolStatsJson().isBlank()
                ? List.of()
                : json.readValue(entity.getToolStatsJson(), TOOL_STATS_LIST);

        return new EvalReport.AttemptReport(
            entity.getBatchId(),
            entity.getExperimentName(),
            entity.getCaseId(),
            entity.getCaseVersion(),
            entity.getSuite(),
            entity.getAttemptNo() == null ? 1 : entity.getAttemptNo(),
            entity.getRootRunId(),
            rootRunIds,
            entity.getRunStatus(),
            EvalReport.Verdict.valueOf(entity.getVerdict()),
            entity.getFailureCategory(),
            entity.getFailureSummary(),
            entity.getModel(),
            baseUrl,
            entity.getCodeVersion(),
            entity.getPromptVersion(),
            entity.getToolVersion(),
            entity.getWallClockMs() == null ? 0L : entity.getWallClockMs(),
            entity.getTtftMs(),
            entity.getModelTimeMs(),
            entity.getToolTimeMs(),
            entity.getRounds(),
            entity.getToolCalls() == null ? 0 : entity.getToolCalls(),
            entity.getToolSucceeded() == null ? 0 : entity.getToolSucceeded(),
            entity.getToolFailed() == null ? 0 : entity.getToolFailed(),
            entity.getToolUndetermined() == null ? 0 : entity.getToolUndetermined(),
            toDouble(entity.getToolSuccessRate()),
            toolStats,
            entity.getPromptTokens(),
            entity.getCachedTokens(),
            toDouble(entity.getCacheHitRate()),
            entity.getCompletionTokens(),
            entity.getReasoningTokens(),
            toDouble(entity.getEstimatedCost()),
            entity.getCurrency(),
            entity.getFinalResponse(),
            entity.getCriteriaPassed() == null ? 0 : entity.getCriteriaPassed(),
            entity.getCriteriaFailed() == null ? 0 : entity.getCriteriaFailed(),
            entity.getCriteriaNotRun() == null ? 0 : entity.getCriteriaNotRun(),
            entity.getCriteriaTotal() == null ? 0 : entity.getCriteriaTotal(),
            toDouble(entity.getCriteriaPassRate()),
            criteria,
            List.of(),
            evidence,
            entity.getEvidencePath());
    }

    static EvalReport.BatchMeta toBatchMeta(EvalBatchEntity entity, ObjectMapper json)
        throws IOException {
        Map<String, Object> config =
            entity.getConfigJson() == null || entity.getConfigJson().isBlank()
                ? Map.of()
                : json.readValue(entity.getConfigJson(), CONFIG_MAP);
        return new EvalReport.BatchMeta(
            entity.getBatchId(),
            entity.getExperimentName(),
            entity.getExperimentNotes(),
            entity.getCodeVersion(),
            entity.getCodeDirty(),
            entity.getPromptVersion(),
            entity.getToolVersion(),
            entity.getModel(),
            entity.getProfileName(),
            entity.getBaseUrl(),
            entity.getCurrency(),
            config);
    }

    private static BigDecimal scaleDecimal(Double value, int scale) {
        if (value == null || value.isNaN() || value.isInfinite()) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP);
    }

    private static Double toDouble(BigDecimal value) {
        return value == null ? null : value.doubleValue();
    }
}
