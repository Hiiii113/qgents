package qg.qgent.eval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 评测结果结构、JSON 落盘与 Markdown 汇总/基线对比渲染。
 */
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

        /**
         * 兼容旧构造签名的便捷构造器（主要供单测构造最小尝试样本）。
         */
        public AttemptReport(
            String caseId,
            String suite,
            int attempt,
            Long rootRunId,
            String runStatus,
            Verdict verdict,
            String model,
            String baseUrl,
            long wallClockMs,
            Long ttftMs,
            long modelTimeMs,
            long toolTimeMs,
            int rounds,
            int toolCalls,
            int failedToolCalls,
            long promptTokens,
            long cachedTokens,
            double cacheHitRate,
            long completionTokens,
            long reasoningTokens,
            double estimatedCost,
            String currency,
            String finalResponse,
            List<CheckResult> checks,
            List<String> evidence) {
            this(
                null,
                null,
                caseId,
                "",
                suite,
                attempt,
                rootRunId,
                rootRunId == null ? List.of() : List.of(rootRunId),
                runStatus,
                verdict,
                verdict == Verdict.PASS ? null : verdict.name(),
                null,
                model,
                baseUrl,
                null,
                null,
                null,
                wallClockMs,
                ttftMs,
                modelTimeMs,
                toolTimeMs,
                rounds,
                toolCalls,
                Math.max(0, toolCalls - failedToolCalls),
                failedToolCalls,
                0,
                toolCalls == 0 ? null : (double) Math.max(0, toolCalls - failedToolCalls) / toolCalls,
                List.of(),
                promptTokens,
                cachedTokens,
                cacheHitRate,
                completionTokens,
                reasoningTokens,
                estimatedCost,
                currency,
                finalResponse,
                0,
                0,
                0,
                0,
                null,
                List.of(),
                checks == null ? List.of() : checks,
                evidence == null ? List.of() : evidence,
                null);
        }

        public int failedToolCalls() {
            return toolFailed;
        }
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

        /**
         * 兼容旧构造签名的便捷构造器（供历史基线与单测使用）。
         */
        public SuiteReport(
            String batchId,
            String createdAt,
            String model,
            String baseUrl,
            String currency,
            int totalAttempts,
            int passed,
            int failed,
            int timedOut,
            int errored,
            double passRate,
            double totalCost,
            Double costPerPass,
            double avgWallClockMs,
            double p50WallClockMs,
            Double avgTtftMs,
            double avgModelTimeMs,
            double avgToolTimeMs,
            double avgRounds,
            long totalPromptTokens,
            long totalCachedTokens,
            long totalCompletionTokens,
            double cacheHitRate,
            List<CaseSummary> cases) {
            this(
                batchId,
                createdAt,
                null,
                null,
                null,
                null,
                null,
                null,
                model,
                null,
                baseUrl,
                currency,
                Map.of(),
                totalAttempts,
                Math.max(0, totalAttempts - errored),
                passed,
                failed,
                timedOut,
                errored,
                passRate,
                passRate,
                null,
                null,
                0,
                cases == null ? 0 : cases.size(),
                0,
                0,
                0,
                0,
                totalCost,
                costPerPass,
                totalAttempts,
                avgWallClockMs,
                p50WallClockMs,
                avgTtftMs,
                avgTtftMs == null ? 0 : totalAttempts,
                avgModelTimeMs,
                avgToolTimeMs,
                avgRounds,
                totalPromptTokens,
                totalCachedTokens,
                totalCompletionTokens,
                0L,
                cacheHitRate,
                totalAttempts,
                0,
                0,
                0,
                0,
                null,
                List.of(),
                cases == null ? List.of() : cases,
                List.of(),
                null);
        }
    }

    private EvalReport() {}

    public static SuiteReport summarize(
        String batchId,
        String model,
        String baseUrl,
        String currency,
        List<AttemptReport> attempts) {
        return summarize(
            new BatchMeta(
                batchId, null, null, null, null, null, null, model, null, baseUrl, currency, Map.of()),
            attempts,
            null);
    }

    public static SuiteReport summarize(
        BatchMeta meta,
        List<AttemptReport> attempts,
        EvalComparison.ComparisonReport comparison) {
        Map<String, List<AttemptReport>> byCase = new LinkedHashMap<>();
        for (AttemptReport attempt : attempts) {
            byCase.computeIfAbsent(attempt.caseId(), ignored -> new ArrayList<>()).add(attempt);
        }

        List<CaseSummary> caseSummaries = new ArrayList<>();
        for (Map.Entry<String, List<AttemptReport>> entry : byCase.entrySet()) {
            List<AttemptReport> list = entry.getValue();
            List<AttemptReport> valid =
                list.stream().filter(a -> a.verdict() != Verdict.ERROR).toList();
            int pass = (int) valid.stream().filter(a -> a.verdict() == Verdict.PASS).count();
            int fail = (int) valid.stream().filter(a -> a.verdict() == Verdict.FAIL).count();
            int timeout = (int) valid.stream().filter(a -> a.verdict() == Verdict.TIMEOUT).count();
            int error = list.size() - valid.size();
            int validCount = valid.size();
            Double casePassRate = validCount == 0 ? null : (double) pass / validCount;

            List<AttemptReport> withCriteria =
                valid.stream().filter(a -> a.criteriaTotal() > 0).toList();
            Double caseCriteriaRate =
                withCriteria.isEmpty()
                    ? null
                    : withCriteria.stream()
                        .mapToDouble(a -> (double) a.criteriaPassed() / a.criteriaTotal())
                        .average()
                        .orElse(0.0);
            Double caseCoverage =
                withCriteria.isEmpty()
                    ? null
                    : withCriteria.stream()
                        .mapToDouble(
                            a -> (double) (a.criteriaPassed() + a.criteriaFailed()) / a.criteriaTotal())
                        .average()
                        .orElse(0.0);
            int cPassSum = valid.stream().mapToInt(AttemptReport::criteriaPassed).sum();
            int cFailSum = valid.stream().mapToInt(AttemptReport::criteriaFailed).sum();
            int cNotRunSum = valid.stream().mapToInt(AttemptReport::criteriaNotRun).sum();
            int cTotalSum = valid.stream().mapToInt(AttemptReport::criteriaTotal).sum();

            List<AttemptReport> speedSource = valid.isEmpty() ? list : valid;
            double avgWall =
                speedSource.stream().mapToLong(AttemptReport::wallClockMs).average().orElse(0.0);
            List<Long> ttfts =
                speedSource.stream().map(AttemptReport::ttftMs).filter(v -> v != null).toList();
            Double avgTtft =
                ttfts.isEmpty()
                    ? null
                    : ttfts.stream().mapToLong(Long::longValue).average().orElse(0.0);
            List<Integer> rounds =
                speedSource.stream().map(AttemptReport::rounds).filter(v -> v != null).toList();
            Double avgRounds =
                rounds.isEmpty()
                    ? null
                    : rounds.stream().mapToInt(Integer::intValue).average().orElse(0.0);
            List<Double> costs =
                list.stream().map(AttemptReport::estimatedCost).filter(v -> v != null).toList();
            Double totalCost =
                costs.isEmpty() ? null : costs.stream().mapToDouble(Double::doubleValue).sum();

            int toolCalls = valid.stream().mapToInt(AttemptReport::toolCalls).sum();
            int toolOk = valid.stream().mapToInt(AttemptReport::toolSucceeded).sum();
            int toolFail = valid.stream().mapToInt(AttemptReport::toolFailed).sum();
            int toolUndet = valid.stream().mapToInt(AttemptReport::toolUndetermined).sum();
            int decided = toolOk + toolFail;
            Double toolSr = decided == 0 ? null : (double) toolOk / decided;

            caseSummaries.add(
                new CaseSummary(
                    entry.getKey(),
                    list.getFirst().caseVersion(),
                    list.getFirst().suite(),
                    list.size(),
                    validCount,
                    pass,
                    fail,
                    timeout,
                    error,
                    casePassRate,
                    caseCriteriaRate,
                    caseCoverage,
                    cPassSum,
                    cFailSum,
                    cNotRunSum,
                    cTotalSum,
                    avgWall,
                    avgTtft,
                    avgRounds,
                    totalCost,
                    pass == 0 || totalCost == null ? null : totalCost / pass,
                    toolCalls,
                    toolOk,
                    toolFail,
                    toolUndet,
                    toolSr,
                    aggregateCriteriaBreakdown(valid)));
        }

        List<AttemptReport> validAttempts =
            attempts.stream().filter(a -> a.verdict() != Verdict.ERROR).toList();
        int total = attempts.size();
        int validCount = validAttempts.size();
        int pass = (int) validAttempts.stream().filter(a -> a.verdict() == Verdict.PASS).count();
        int fail = (int) validAttempts.stream().filter(a -> a.verdict() == Verdict.FAIL).count();
        int timeout = (int) validAttempts.stream().filter(a -> a.verdict() == Verdict.TIMEOUT).count();
        int error = total - validCount;
        Double passRate = validCount == 0 ? null : (double) pass / validCount;

        List<Double> casePassRates =
            caseSummaries.stream().map(CaseSummary::passRate).filter(v -> v != null).toList();
        Double eqCasePassRate =
            casePassRates.isEmpty()
                ? null
                : casePassRates.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

        List<Double> caseCriteriaRates =
            caseSummaries.stream().map(CaseSummary::criteriaPassRate).filter(v -> v != null).toList();
        Double eqCriteriaRate =
            caseCriteriaRates.isEmpty()
                ? null
                : caseCriteriaRates.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

        List<Double> caseCoverages =
            caseSummaries.stream()
                .map(CaseSummary::criteriaEvaluatedCoverage)
                .filter(v -> v != null)
                .toList();
        Double eqCoverage =
            caseCoverages.isEmpty()
                ? null
                : caseCoverages.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

        int totalCPass = validAttempts.stream().mapToInt(AttemptReport::criteriaPassed).sum();
        int totalCFail = validAttempts.stream().mapToInt(AttemptReport::criteriaFailed).sum();
        int totalCNotRun = validAttempts.stream().mapToInt(AttemptReport::criteriaNotRun).sum();
        int totalCTotal = validAttempts.stream().mapToInt(AttemptReport::criteriaTotal).sum();

        List<AttemptReport> metricSource = validAttempts.isEmpty() ? attempts : validAttempts;
        List<Long> walls =
            metricSource.stream()
                .map(AttemptReport::wallClockMs)
                .sorted(Comparator.naturalOrder())
                .toList();
        double p50Wall = walls.isEmpty() ? 0.0 : walls.get(walls.size() / 2);
        double avgWall =
            metricSource.stream().mapToLong(AttemptReport::wallClockMs).average().orElse(0.0);
        List<Long> ttfts =
            metricSource.stream().map(AttemptReport::ttftMs).filter(v -> v != null).toList();
        Double avgTtft =
            ttfts.isEmpty()
                ? null
                : ttfts.stream().mapToLong(Long::longValue).average().orElse(0.0);
        List<Long> modelTimes =
            metricSource.stream().map(AttemptReport::modelTimeMs).filter(v -> v != null).toList();
        Double avgModel =
            modelTimes.isEmpty()
                ? null
                : modelTimes.stream().mapToLong(Long::longValue).average().orElse(0.0);
        List<Long> toolTimes =
            metricSource.stream().map(AttemptReport::toolTimeMs).filter(v -> v != null).toList();
        Double avgTool =
            toolTimes.isEmpty()
                ? null
                : toolTimes.stream().mapToLong(Long::longValue).average().orElse(0.0);
        List<Integer> rounds =
            metricSource.stream().map(AttemptReport::rounds).filter(v -> v != null).toList();
        Double avgRounds =
            rounds.isEmpty()
                ? null
                : rounds.stream().mapToInt(Integer::intValue).average().orElse(0.0);

        List<AttemptReport> withTokens =
            metricSource.stream()
                .filter(a -> a.promptTokens() != null || a.completionTokens() != null)
                .toList();
        Long totalPrompt =
            withTokens.isEmpty()
                ? null
                : withTokens.stream()
                    .mapToLong(a -> a.promptTokens() == null ? 0L : a.promptTokens())
                    .sum();
        Long totalCached =
            withTokens.isEmpty()
                ? null
                : withTokens.stream()
                    .mapToLong(a -> a.cachedTokens() == null ? 0L : a.cachedTokens())
                    .sum();
        Long totalCompletion =
            withTokens.isEmpty()
                ? null
                : withTokens.stream()
                    .mapToLong(a -> a.completionTokens() == null ? 0L : a.completionTokens())
                    .sum();
        Long totalReasoning =
            withTokens.isEmpty()
                ? null
                : withTokens.stream()
                    .mapToLong(a -> a.reasoningTokens() == null ? 0L : a.reasoningTokens())
                    .sum();
        Double cacheRate =
            totalPrompt == null || totalPrompt == 0L
                ? null
                : (double) (totalCached == null ? 0L : totalCached) / totalPrompt;

        List<Double> costs =
            attempts.stream().map(AttemptReport::estimatedCost).filter(v -> v != null).toList();
        Double totalCost =
            costs.isEmpty() ? null : costs.stream().mapToDouble(Double::doubleValue).sum();

        int toolCalls = validAttempts.stream().mapToInt(AttemptReport::toolCalls).sum();
        int toolOk = validAttempts.stream().mapToInt(AttemptReport::toolSucceeded).sum();
        int toolFail = validAttempts.stream().mapToInt(AttemptReport::toolFailed).sum();
        int toolUndet = validAttempts.stream().mapToInt(AttemptReport::toolUndetermined).sum();
        int decided = toolOk + toolFail;
        Double toolSr = decided == 0 ? null : (double) toolOk / decided;
        List<EvalToolStats.ToolStat> mergedTools = mergeToolStats(validAttempts);

        List<ErroredAttemptRef> errors =
            attempts.stream()
                .filter(a -> a.verdict() == Verdict.ERROR)
                .map(
                    a ->
                        new ErroredAttemptRef(
                            a.caseId(),
                            a.attempt(),
                            a.failureCategory(),
                            a.failureSummary(),
                            a.evidencePath()))
                .toList();

        return new SuiteReport(
            meta.batchId(),
            Instant.now().toString(),
            meta.experimentName(),
            meta.experimentNotes(),
            meta.codeVersion(),
            meta.codeDirty(),
            meta.promptVersion(),
            meta.toolVersion(),
            meta.model(),
            meta.profileName(),
            meta.baseUrl(),
            meta.currency(),
            meta.config() == null ? Map.of() : meta.config(),
            total,
            validCount,
            pass,
            fail,
            timeout,
            error,
            passRate,
            eqCasePassRate,
            eqCriteriaRate,
            eqCoverage,
            caseCriteriaRates.size(),
            caseSummaries.size(),
            totalCPass,
            totalCFail,
            totalCNotRun,
            totalCTotal,
            totalCost,
            pass == 0 || totalCost == null ? null : totalCost / pass,
            costs.size(),
            avgWall,
            p50Wall,
            avgTtft,
            ttfts.size(),
            avgModel,
            avgTool,
            avgRounds,
            totalPrompt,
            totalCached,
            totalCompletion,
            totalReasoning,
            cacheRate,
            withTokens.size(),
            toolCalls,
            toolOk,
            toolFail,
            toolUndet,
            toolSr,
            mergedTools,
            caseSummaries,
            errors,
            comparison);
    }

    public static void writeAll(
        Path batchDir,
        SuiteReport suite,
        List<AttemptReport> attempts,
        SuiteReport baseline,
        ObjectMapper mapper)
        throws IOException {
        ObjectMapper pretty = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        Files.createDirectories(batchDir);
        for (AttemptReport attempt : attempts) {
            Path caseDir = batchDir.resolve(attempt.caseId());
            Files.createDirectories(caseDir);
            pretty.writeValue(caseDir.resolve("attempt-" + attempt.attempt() + ".json").toFile(), attempt);
        }
        pretty.writeValue(batchDir.resolve("suite.json").toFile(), suite);
        Files.writeString(batchDir.resolve("report.md"), renderMarkdown(suite, baseline));
    }

    public static SuiteReport readSuite(Path path, ObjectMapper mapper) throws IOException {
        Path file = Files.isDirectory(path) ? path.resolve("suite.json") : path;
        return mapper.readValue(file.toFile(), SuiteReport.class);
    }

    public static List<AttemptReport> readAttemptsFromDir(Path batchDir, ObjectMapper mapper)
        throws IOException {
        Path root = Files.isDirectory(batchDir) ? batchDir : batchDir.getParent();
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        List<AttemptReport> list = new ArrayList<>();
        try (var stream = Files.walk(root, 2)) {
            List<Path> files =
                stream
                    .filter(Files::isRegularFile)
                    .filter(
                        p -> {
                            String name = p.getFileName().toString();
                            return name.startsWith("attempt-") && name.endsWith(".json");
                        })
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path file : files) {
                list.add(mapper.readValue(file.toFile(), AttemptReport.class));
            }
        }
        return list;
    }

    public static String renderMarkdown(SuiteReport suite, SuiteReport legacyBaseline) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Qgents Agent Eval Report — ").append(suite.batchId()).append("\n\n");
        if (suite.experimentName() != null && !suite.experimentName().isBlank()) {
            sb.append("- **Experiment**: `").append(suite.experimentName()).append("`");
            if (suite.experimentNotes() != null && !suite.experimentNotes().isBlank()) {
                sb.append(" — ").append(suite.experimentNotes());
            }
            sb.append("\n");
        }
        sb.append("- **Model**: `").append(suite.model()).append("`");
        if (suite.codeVersion() != null && !suite.codeVersion().isBlank()) {
            sb.append(" | **Code**: `").append(suite.codeVersion())
                .append(Boolean.TRUE.equals(suite.codeDirty()) ? " (dirty)" : "")
                .append("`");
        }
        if (suite.promptVersion() != null && !suite.promptVersion().isBlank()) {
            sb.append(" | **Prompt**: `").append(suite.promptVersion()).append("`");
        }
        if (suite.toolVersion() != null && !suite.toolVersion().isBlank()) {
            sb.append(" | **Tools**: `").append(suite.toolVersion()).append("`");
        }
        sb.append("\n");
        sb.append("- **Base URL**: `").append(suite.baseUrl()).append("`\n");

        String deltaSuffix = "";
        if (suite.comparison() != null
            && suite.comparison().hasBaseline()
            && suite.comparison().passRatePp() != null
            && suite.comparison().passRatePp().delta() != null) {
            deltaSuffix =
                String.format(
                    Locale.ROOT,
                    " (共同题 Δ %+.1f pp, n=%d)",
                    suite.comparison().passRatePp().delta(),
                    suite.comparison().passRatePp().pairedCases());
        } else if (legacyBaseline != null
            && suite.passRate() != null
            && legacyBaseline.passRate() != null) {
            deltaSuffix =
                String.format(
                    Locale.ROOT, " (Δ %+.1f%%)", (suite.passRate() - legacyBaseline.passRate()) * 100);
        }

        sb.append(
            String.format(
                Locale.ROOT,
                "- **Pass Rate**: %s (%d/%d valid, total=%d, fail=%d, timeout=%d, error=%d)%s\n",
                fmtPct(suite.passRate()),
                suite.passed(),
                suite.validAttempts(),
                suite.totalAttempts(),
                suite.failed(),
                suite.timedOut(),
                suite.errored(),
                deltaSuffix));

        if (suite.totalCriteriaTotal() > 0 || suite.criteriaPassRate() != null) {
            sb.append(
                String.format(
                    Locale.ROOT,
                    "- **Criteria Pass Rate** (per-case equal-weight): %s | **Evaluated Coverage**: %s (%d/%d evaluated, not_run=%d, cases=%d/%d)\n",
                    fmtPct(suite.criteriaPassRate()),
                    fmtPct(suite.criteriaEvaluatedCoverage()),
                    suite.totalCriteriaPassed() + suite.totalCriteriaFailed(),
                    suite.totalCriteriaTotal(),
                    suite.totalCriteriaNotRun(),
                    suite.casesWithCriteria(),
                    suite.totalCases()));
        }

        sb.append(
            String.format(
                Locale.ROOT,
                "- **Cost**: %s | **Cost/Pass**: %s | **Tokens**: in=%s (cached=%s, %s), out=%s, reasoning=%s (samples=%d/%d)\n",
                suite.totalCost() == null
                    ? "N/A"
                    : String.format(Locale.ROOT, "%.4f %s", suite.totalCost(), suite.currency()),
                suite.costPerPass() == null
                    ? "N/A"
                    : String.format(Locale.ROOT, "%.4f %s", suite.costPerPass(), suite.currency()),
                fmtLong(suite.totalPromptTokens()),
                fmtLong(suite.totalCachedTokens()),
                fmtPct(suite.cacheHitRate()),
                fmtLong(suite.totalCompletionTokens()),
                fmtLong(suite.totalReasoningTokens()),
                suite.tokenSamples(),
                suite.validAttempts()));

        sb.append(
            String.format(
                Locale.ROOT,
                "- **Speed**: avg=%.0fms (p50=%.0fms) | TTFT=%s (n=%d) | model=%s | tool=%s | avgRounds=%s\n",
                suite.avgWallClockMs(),
                suite.p50WallClockMs(),
                suite.avgTtftMs() == null ? "N/A" : String.format(Locale.ROOT, "%.0fms", suite.avgTtftMs()),
                suite.ttftSamples(),
                suite.avgModelTimeMs() == null
                    ? "N/A"
                    : String.format(Locale.ROOT, "%.0fms", suite.avgModelTimeMs()),
                suite.avgToolTimeMs() == null
                    ? "N/A"
                    : String.format(Locale.ROOT, "%.0fms", suite.avgToolTimeMs()),
                suite.avgRounds() == null ? "N/A" : String.format(Locale.ROOT, "%.1f", suite.avgRounds())));

        sb.append(
            String.format(
                Locale.ROOT,
                "- **Tools** (#59 口径): total=%d (ok=%d, failed=%d, undetermined=%d) | **Success Rate**: %s\n\n",
                suite.totalToolCalls(),
                suite.totalToolSucceeded(),
                suite.totalToolFailed(),
                suite.totalToolUndetermined(),
                fmtPct(suite.toolSuccessRate())));

        if (suite.comparison() != null) {
            renderComparison(sb, suite.comparison());
        }

        if (suite.toolStats() != null && !suite.toolStats().isEmpty()) {
            sb.append("## Tool Summary\n\n");
            sb.append("| Tool | Total | OK | Failed | Undetermined | Success Rate | Avg Duration (samples) |\n");
            sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: |\n");
            for (EvalToolStats.ToolStat t : suite.toolStats()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "| `%s` | %d | %d | %d | %d | %s | %s (%d) |\n",
                        t.tool(),
                        t.total(),
                        t.succeeded(),
                        t.failed(),
                        t.undetermined(),
                        fmtPct(t.successRate()),
                        t.avgDurationMs() == null
                            ? "N/A"
                            : String.format(Locale.ROOT, "%.0fms", t.avgDurationMs()),
                        t.durationSamples()));
            }
            sb.append("\n");
        }

        if (suite.errors() != null && !suite.errors().isEmpty()) {
            sb.append("## Errored Attempts (Excluded from Valid Pass Rate)\n\n");
            for (ErroredAttemptRef err : suite.errors()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "- `%s` #%d [%s]: %s\n",
                        err.caseId(),
                        err.attempt(),
                        err.failureCategory() == null ? "ERROR" : err.failureCategory(),
                        err.failureSummary() == null ? "" : err.failureSummary()));
            }
            sb.append("\n");
        }

        sb.append("## Cases\n\n");
        sb.append(
            "| Case | Suite | Pass (valid) | Criteria | Coverage | Avg Wall | Avg TTFT | Avg Rounds | Tool SR | Cost |\n");
        sb.append("| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (CaseSummary c : suite.cases()) {
            sb.append(
                String.format(
                    Locale.ROOT,
                    "| %s | %s | %d/%d (%s%s) | %s | %s | %.0fms | %s | %s | %s | %s |\n",
                    c.caseId(),
                    c.suite(),
                    c.passed(),
                    c.validAttempts(),
                    fmtPct(c.passRate()),
                    c.errored() > 0 ? ", err=" + c.errored() : "",
                    fmtPct(c.criteriaPassRate()),
                    fmtPct(c.criteriaEvaluatedCoverage()),
                    c.avgWallClockMs(),
                    c.avgTtftMs() == null ? "N/A" : String.format(Locale.ROOT, "%.0fms", c.avgTtftMs()),
                    c.avgRounds() == null ? "N/A" : String.format(Locale.ROOT, "%.1f", c.avgRounds()),
                    fmtPct(c.toolSuccessRate()),
                    c.totalCost() == null
                        ? "N/A"
                        : String.format(Locale.ROOT, "%.4f %s", c.totalCost(), suite.currency())));
        }
        return sb.toString();
    }

    private static void renderComparison(StringBuilder sb, EvalComparison.ComparisonReport cmp) {
        sb.append("## Baseline Comparison\n\n");
        if (!cmp.hasBaseline()) {
            sb.append("- **Status**: 无可比基线，仅报告当前结果。\n");
            sb.append("- **Reason**: ").append(cmp.baselineReason()).append("\n\n");
            return;
        }
        sb.append("- **Baseline Batch**: `").append(cmp.baselineBatchId()).append("`");
        if (cmp.baselineExperimentName() != null && !cmp.baselineExperimentName().isBlank()) {
            sb.append(" (`").append(cmp.baselineExperimentName()).append("`)");
        }
        sb.append(" | **Mode**: ").append(cmp.selectionMode()).append("\n");
        sb.append("- **Note**: ").append(cmp.baselineReason())
            .append("。小样本仅报告观测变化，不代表已证明因果关系。\n\n");

        if (cmp.configDiffs() != null && !cmp.configDiffs().isEmpty()) {
            sb.append("### Experiment & Config Diffs\n\n");
            sb.append("| Field | Baseline | Current |\n");
            sb.append("| :--- | :--- | :--- |\n");
            for (EvalComparison.ConfigDiff diff : cmp.configDiffs()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "| `%s` | %s | %s |\n",
                        diff.field(),
                        diff.baselineValue() == null ? "null" : diff.baselineValue(),
                        diff.currentValue() == null ? "null" : diff.currentValue()));
            }
            sb.append("\n");
        }

        sb.append("### Common Comparable Cases (n=").append(cmp.commonCaseCount()).append(", equal-weighted per case)\n\n");
        sb.append("| Metric | Baseline | Current | Delta | Paired (Missing B/C) |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: |\n");
        appendMetricRow(sb, "Whole-Case Pass Rate (%)", cmp.passRatePp(), "%.1f%%", "%+.1f pp");
        appendMetricRow(sb, "Criteria Pass Rate (%)", cmp.criteriaPassRatePp(), "%.1f%%", "%+.1f pp");
        appendMetricRow(sb, "Avg Rounds", cmp.avgRounds(), "%.2f", "%+.2f");
        appendMetricRow(sb, "Avg Wall Clock (ms)", cmp.avgWallClockMs(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg TTFT (ms)", cmp.avgTtftMs(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Tool Success Rate (%)", cmp.toolSuccessRatePp(), "%.1f%%", "%+.1f pp");
        appendMetricRow(sb, "Avg Prompt Tokens", cmp.avgPromptTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Completion Tokens", cmp.avgCompletionTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Reasoning Tokens", cmp.avgReasoningTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Cached Tokens", cmp.avgCachedTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Total Tokens", cmp.avgTotalTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Cost", cmp.avgCost(), "%.4f", "%+.4f");
        sb.append("\n");

        if (cmp.bothPassedEfficiency() != null) {
            EvalComparison.BothPassedEfficiency bp = cmp.bothPassedEfficiency();
            sb.append(
                String.format(
                    Locale.ROOT,
                    "### Both-Passed Efficiency Subset (cases=%d, attempts B=%d / C=%d)\n\n",
                    bp.caseCount(),
                    bp.baselinePassedAttempts(),
                    bp.currentPassedAttempts()));
            if (bp.caseCount() == 0) {
                sb.append("无双方均通过的可比样本。\n\n");
            } else {
                sb.append("| Metric | Baseline | Current | Delta | Paired (Missing B/C) |\n");
                sb.append("| :--- | :---: | :---: | :---: | :---: |\n");
                appendMetricRow(sb, "Avg Rounds", bp.avgRounds(), "%.2f", "%+.2f");
                appendMetricRow(sb, "Avg Wall Clock (ms)", bp.avgWallClockMs(), "%.0f", "%+.0f");
                appendMetricRow(sb, "Avg TTFT (ms)", bp.avgTtftMs(), "%.0f", "%+.0f");
                appendMetricRow(sb, "Avg Model Time (ms)", bp.avgModelTimeMs(), "%.0f", "%+.0f");
                appendMetricRow(sb, "Avg Tool Time (ms)", bp.avgToolTimeMs(), "%.0f", "%+.0f");
                appendMetricRow(sb, "Avg Total Tokens", bp.avgTotalTokens(), "%.0f", "%+.0f");
                appendMetricRow(sb, "Avg Cost", bp.avgCost(), "%.4f", "%+.4f");
                appendMetricRow(sb, "Tool Success Rate (%)", bp.toolSuccessRatePp(), "%.1f%%", "%+.1f pp");
                sb.append("\n");
            }
        }

        if (cmp.improvedCases() != null && !cmp.improvedCases().isEmpty()) {
            sb.append("### Improved Cases\n\n");
            for (EvalComparison.CaseDelta c : cmp.improvedCases()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "- `%s`: pass %s -> %s, criteria %s -> %s",
                        c.caseId(),
                        fmtPct(c.baselinePassRate()),
                        fmtPct(c.currentPassRate()),
                        fmtPct(c.baselineCriteriaPassRate()),
                        fmtPct(c.currentCriteriaPassRate())));
                if (!c.improvedCriteria().isEmpty()) {
                    sb.append(" | improved criteria: ")
                        .append(
                            c.improvedCriteria().stream()
                                .map(EvalComparison.CriterionTransition::criterionId)
                                .reduce((a, b) -> a + ", " + b)
                                .orElse(""));
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        if (cmp.regressedCases() != null && !cmp.regressedCases().isEmpty()) {
            sb.append("### Regressed Cases\n\n");
            for (EvalComparison.CaseDelta c : cmp.regressedCases()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "- `%s`: pass %s -> %s, criteria %s -> %s",
                        c.caseId(),
                        fmtPct(c.baselinePassRate()),
                        fmtPct(c.currentPassRate()),
                        fmtPct(c.baselineCriteriaPassRate()),
                        fmtPct(c.currentCriteriaPassRate())));
                if (!c.regressedCriteria().isEmpty()) {
                    sb.append(" | regressed criteria: ")
                        .append(
                            c.regressedCriteria().stream()
                                .map(EvalComparison.CriterionTransition::criterionId)
                                .reduce((a, b) -> a + ", " + b)
                                .orElse(""));
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        if ((cmp.changedCases() != null && !cmp.changedCases().isEmpty())
            || (cmp.addedCases() != null && !cmp.addedCases().isEmpty())
            || (cmp.removedCases() != null && !cmp.removedCases().isEmpty())) {
            sb.append("### Non-Comparable Scope Changes\n\n");
            for (EvalComparison.ChangedCaseInfo ch : cmp.changedCases()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "- **Changed**: `%s` (`%s` -> `%s`)\n",
                        ch.caseId(),
                        shortHash(ch.baselineVersion()),
                        shortHash(ch.currentVersion())));
            }
            for (String added : cmp.addedCases()) {
                sb.append("- **Added**: `").append(added).append("`\n");
            }
            for (String removed : cmp.removedCases()) {
                sb.append("- **Removed**: `").append(removed).append("`\n");
            }
            sb.append("\n");
        }
    }

    private static void appendMetricRow(
        StringBuilder sb,
        String label,
        EvalComparison.MetricDelta delta,
        String valFmt,
        String deltaFmt) {
        if (delta == null) return;
        sb.append(
            String.format(
                Locale.ROOT,
                "| %s | %s | %s | %s | %d (%d/%d) |\n",
                label,
                delta.baseline() == null ? "N/A" : String.format(Locale.ROOT, valFmt, delta.baseline()),
                delta.current() == null ? "N/A" : String.format(Locale.ROOT, valFmt, delta.current()),
                delta.delta() == null ? "N/A" : String.format(Locale.ROOT, deltaFmt, delta.delta()),
                delta.pairedCases(),
                delta.missingBaseline(),
                delta.missingCurrent()));
    }

    private static List<CriterionAggregate> aggregateCriteriaBreakdown(List<AttemptReport> attempts) {
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (AttemptReport attempt : attempts) {
            if (attempt.criteria() == null) continue;
            for (CriterionResult c : attempt.criteria()) {
                names.putIfAbsent(c.id(), c.name());
                int[] arr = counts.computeIfAbsent(c.id(), ignored -> new int[4]);
                switch (c.status()) {
                    case PASS -> arr[0]++;
                    case FAIL -> arr[1]++;
                    case NOT_RUN -> arr[2]++;
                }
                arr[3]++;
            }
        }
        List<CriterionAggregate> result = new ArrayList<>(counts.size());
        for (Map.Entry<String, int[]> entry : counts.entrySet()) {
            int[] arr = entry.getValue();
            result.add(
                new CriterionAggregate(
                    entry.getKey(), names.get(entry.getKey()), arr[0], arr[1], arr[2], arr[3]));
        }
        return result;
    }

    private static List<EvalToolStats.ToolStat> mergeToolStats(List<AttemptReport> attempts) {
        Map<String, long[]> acc = new TreeMap<>();
        for (AttemptReport attempt : attempts) {
            if (attempt.toolStats() == null) continue;
            for (EvalToolStats.ToolStat t : attempt.toolStats()) {
                // [total, ok, fail, undet, durSum, durSamples]
                long[] arr = acc.computeIfAbsent(t.tool(), ignored -> new long[6]);
                arr[0] += t.total();
                arr[1] += t.succeeded();
                arr[2] += t.failed();
                arr[3] += t.undetermined();
                if (t.totalDurationMs() != null && t.durationSamples() > 0) {
                    arr[4] += t.totalDurationMs();
                    arr[5] += t.durationSamples();
                }
            }
        }
        List<EvalToolStats.ToolStat> merged = new ArrayList<>(acc.size());
        for (Map.Entry<String, long[]> entry : acc.entrySet()) {
            long[] arr = entry.getValue();
            long decided = arr[1] + arr[2];
            Double sr = decided == 0 ? null : (double) arr[1] / decided;
            Long durSum = arr[5] == 0 ? null : arr[4];
            Double durAvg = arr[5] == 0 ? null : (double) arr[4] / arr[5];
            merged.add(
                new EvalToolStats.ToolStat(
                    entry.getKey(),
                    (int) arr[0],
                    (int) arr[1],
                    (int) arr[2],
                    (int) arr[3],
                    sr,
                    durSum,
                    durAvg,
                    (int) arr[5]));
        }
        return merged;
    }

    private static String fmtPct(Double rate) {
        return rate == null ? "N/A" : String.format(Locale.ROOT, "%.1f%%", rate * 100.0);
    }

    private static String fmtLong(Long value) {
        return value == null ? "N/A" : String.valueOf(value);
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.isBlank()) return "none";
        return hash.length() > 8 ? hash.substring(0, 8) : hash;
    }
}
