package qg.qgent.eval;

import qg.qgent.eval.EvalReport.*;
import java.time.Instant;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 按题目和批次汇总尝试结果。 */
public final class EvalReportSummary {
    private EvalReportSummary() {}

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

}
