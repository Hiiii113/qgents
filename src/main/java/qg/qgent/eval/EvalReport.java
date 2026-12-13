package qg.qgent.eval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/** 评测结果与批次报告的数据结构。 */
public final class EvalReport {

    public enum Verdict {
        PASS,
        FAIL,
        TIMEOUT,
        ERROR
    }

    public enum CriterionStatus {
        PASS,
        FAIL,
        NOT_RUN
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CriterionResult(
        String id,
        String kind,
        String name,
        CriterionStatus status,
        boolean required,
        String summary) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CriterionAggregate(
        String id, String name, int passed, int failed, int notRun, int total) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CheckResult(String kind, boolean passed, String detail) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ErroredAttemptRef(
        String caseId,
        int attempt,
        String failureCategory,
        String failureSummary,
        String evidencePath) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchMeta(
        String batchId,
        String experimentName,
        String experimentNotes,
        String codeVersion,
        Boolean codeDirty,
        String promptVersion,
        String toolVersion,
        String model,
        String profileName,
        String baseUrl,
        String currency,
        Map<String, Object> config) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AttemptReport(
        String batchId,
        String experimentName,
        String caseId,
        String caseVersion,
        String suite,
        int attempt,
        Long rootRunId,
        List<Long> rootRunIds,
        String runStatus,
        Verdict verdict,
        String failureCategory,
        String failureSummary,
        String model,
        String baseUrl,
        String codeVersion,
        String promptVersion,
        String toolVersion,
        long wallClockMs,
        Long ttftMs,
        Long modelTimeMs,
        Long toolTimeMs,
        Integer rounds,
        int toolCalls,
        int toolSucceeded,
        int toolFailed,
        int toolUndetermined,
        Double toolSuccessRate,
        List<EvalToolStats.ToolStat> toolStats,
        Long promptTokens,
        Long cachedTokens,
        Double cacheHitRate,
        Long completionTokens,
        Long reasoningTokens,
        Double estimatedCost,
        String currency,
        String finalResponse,
        int criteriaPassed,
        int criteriaFailed,
        int criteriaNotRun,
        int criteriaTotal,
        Double criteriaPassRate,
        List<CriterionResult> criteria,
        List<CheckResult> checks,
        List<String> evidence,
        String evidencePath) {

    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CaseSummary(
        String caseId,
        String caseVersion,
        String suite,
        int attempts,
        int validAttempts,
        int passed,
        int failed,
        int timedOut,
        int errored,
        Double passRate,
        Double criteriaPassRate,
        Double criteriaEvaluatedCoverage,
        int criteriaPassedSum,
        int criteriaFailedSum,
        int criteriaNotRunSum,
        int criteriaTotalSum,
        double avgWallClockMs,
        Double avgTtftMs,
        Double avgRounds,
        Double totalCost,
        Double costPerPass,
        int toolCalls,
        int toolSucceeded,
        int toolFailed,
        int toolUndetermined,
        Double toolSuccessRate,
        List<CriterionAggregate> criteriaBreakdown) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SuiteReport(
        String batchId,
        String createdAt,
        String experimentName,
        String experimentNotes,
        String codeVersion,
        Boolean codeDirty,
        String promptVersion,
        String toolVersion,
        String model,
        String profileName,
        String baseUrl,
        String currency,
        Map<String, Object> config,
        int totalAttempts,
        int validAttempts,
        int passed,
        int failed,
        int timedOut,
        int errored,
        Double passRate,
        Double equalWeightedCasePassRate,
        Double criteriaPassRate,
        Double criteriaEvaluatedCoverage,
        int casesWithCriteria,
        int totalCases,
        int totalCriteriaPassed,
        int totalCriteriaFailed,
        int totalCriteriaNotRun,
        int totalCriteriaTotal,
        Double totalCost,
        Double costPerPass,
        int costSamples,
        double avgWallClockMs,
        double p50WallClockMs,
        Double avgTtftMs,
        int ttftSamples,
        Double avgModelTimeMs,
        Double avgToolTimeMs,
        Double avgRounds,
        Long totalPromptTokens,
        Long totalCachedTokens,
        Long totalCompletionTokens,
        Long totalReasoningTokens,
        Double cacheHitRate,
        int tokenSamples,
        int totalToolCalls,
        int totalToolSucceeded,
        int totalToolFailed,
        int totalToolUndetermined,
        Double toolSuccessRate,
        List<EvalToolStats.ToolStat> toolStats,
        List<CaseSummary> cases,
        List<ErroredAttemptRef> errors,
        EvalComparison.ComparisonReport comparison) {

    }

    private EvalReport() {}
}
