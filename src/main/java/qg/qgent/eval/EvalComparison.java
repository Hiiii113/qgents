package qg.qgent.eval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * 独立评测跨批次基线选择与对比引擎：
 * 1. 自动选择最近完成的可比批次（同模型、运行预算一致、且存在版本一致的共同题目）；
 * 2. 对共同题目先按题汇总重复尝试，再等权比较整题通过率百分点差、验收点变化、轮次、延迟、工具成功率与 Token；
 * 3. 另列双方均通过的可比样本效率对比；
 * 4. 变更题目、新增题目、删除题目和 ERROR 单列，不混入可比聚合。
 */
public final class EvalComparison {
    private static final double EPS = 1e-9;

    private EvalComparison() {}

    public record BatchSnapshot(
        EvalReport.BatchMeta meta, List<EvalReport.AttemptReport> attempts) {}

    public record SelectionResult(
        BatchSnapshot selected, String mode, String reason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConfigDiff(String field, String baselineValue, String currentValue) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MetricDelta(
        Double baseline,
        Double current,
        Double delta,
        int pairedCases,
        int missingBaseline,
        int missingCurrent) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CriterionTransition(
        String criterionId, String name, Double baselineRate, Double currentRate, String summary) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CaseDelta(
        String caseId,
        String caseVersion,
        String classification,
        int baselineValidAttempts,
        int currentValidAttempts,
        int baselineErrored,
        int currentErrored,
        Double baselinePassRate,
        Double currentPassRate,
        Double passRateDeltaPp,
        Double baselineCriteriaPassRate,
        Double currentCriteriaPassRate,
        Double criteriaPassRateDeltaPp,
        Double baselineAvgRounds,
        Double currentAvgRounds,
        Double baselineAvgWallClockMs,
        Double currentAvgWallClockMs,
        Double baselineAvgTtftMs,
        Double currentAvgTtftMs,
        Double baselineToolSuccessRate,
        Double currentToolSuccessRate,
        Double baselineAvgTotalTokens,
        Double currentAvgTotalTokens,
        List<CriterionTransition> improvedCriteria,
        List<CriterionTransition> regressedCriteria) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChangedCaseInfo(
        String caseId, String baselineVersion, String currentVersion) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ToolDelta(
        String tool,
        int baselineTotal,
        int currentTotal,
        Double baselineSuccessRate,
        Double currentSuccessRate,
        Double successRateDeltaPp,
        Double baselineAvgDurationMs,
        Double currentAvgDurationMs,
        Double durationDeltaMs) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BothPassedEfficiency(
        int caseCount,
        List<String> caseIds,
        int baselinePassedAttempts,
        int currentPassedAttempts,
        MetricDelta avgRounds,
        MetricDelta avgWallClockMs,
        MetricDelta avgTtftMs,
        MetricDelta avgModelTimeMs,
        MetricDelta avgToolTimeMs,
        MetricDelta avgTotalTokens,
        MetricDelta avgCost,
        MetricDelta toolSuccessRatePp) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ComparisonReport(
        boolean hasBaseline,
        String selectionMode,
        String baselineBatchId,
        String baselineExperimentName,
        String baselineReason,
        List<ConfigDiff> configDiffs,
        int commonCaseCount,
        MetricDelta passRatePp,
        MetricDelta criteriaPassRatePp,
        MetricDelta avgRounds,
        MetricDelta avgToolCalls,
        MetricDelta avgWallClockMs,
        MetricDelta avgTtftMs,
        MetricDelta toolSuccessRatePp,
        MetricDelta avgPromptTokens,
        MetricDelta avgCompletionTokens,
        MetricDelta avgReasoningTokens,
        MetricDelta avgCachedTokens,
        MetricDelta cacheHitRatePp,
        MetricDelta avgTotalTokens,
        MetricDelta avgCost,
        BothPassedEfficiency bothPassedEfficiency,
        List<CaseDelta> commonCases,
        List<CaseDelta> improvedCases,
        List<CaseDelta> regressedCases,
        List<ChangedCaseInfo> changedCases,
        List<String> addedCases,
        List<String> removedCases,
        List<ToolDelta> toolDiffs,
        List<EvalReport.ErroredAttemptRef> baselineErrors,
        List<EvalReport.ErroredAttemptRef> currentErrors) {}

    public static SelectionResult selectBaseline(
        BatchSnapshot current, List<BatchSnapshot> completedCandidates) {
        if (completedCandidates == null || completedCandidates.isEmpty()) {
            return new SelectionResult(null, "NONE", "评测库中尚无已完成的历史批次");
        }
        Map<String, String> currentCaseVersions = caseVersions(current.attempts());
        String currentModel = normalize(current.meta().model());
        boolean sawSameModel = false;
        boolean sawCompatibleBudget = false;

        for (BatchSnapshot candidate : completedCandidates) {
            if (candidate == null || candidate.meta() == null) continue;
            if (!currentModel.equalsIgnoreCase(normalize(candidate.meta().model()))) {
                continue;
            }
            sawSameModel = true;
            if (!sameRunBudget(current.meta().config(), candidate.meta().config())) {
                continue;
            }
            sawCompatibleBudget = true;
            Map<String, String> candidateVersions = caseVersions(candidate.attempts());
            int overlap = countMatchingVersions(currentCaseVersions, candidateVersions);
            if (overlap > 0) {
                return new SelectionResult(
                    candidate,
                    "AUTO",
                    "自动选择最近完成的可比批次 "
                        + candidate.meta().batchId()
                        + "（同模型、运行预算一致，共同可比题目 "
                        + overlap
                        + " 道）");
            }
        }
        if (!sawSameModel) {
            return new SelectionResult(
                null, "NONE", "无同模型（model=" + current.meta().model() + "）的已完成历史批次");
        }
        if (!sawCompatibleBudget) {
            return new SelectionResult(
                null,
                "NONE",
                "历史同模型批次的运行预算不一致（maxRounds 或 timeoutOverride 不同），无可比基线");
        }
        return new SelectionResult(null, "NONE", "历史同模型且预算一致的批次中无版本相同的共同题目");
    }

    public static ComparisonReport noBaseline(BatchSnapshot current, String reason) {
        return new ComparisonReport(
            false,
            "NONE",
            null,
            null,
            reason,
            List.of(),
            0,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            extractErrors(current == null ? List.of() : current.attempts()));
    }

    public static ComparisonReport compare(
        BatchSnapshot current, BatchSnapshot baseline, String selectionMode, String reason) {
        List<ConfigDiff> configDiffs = diffConfig(baseline.meta(), current.meta());

        Map<String, List<EvalReport.AttemptReport>> baseByCase = groupByCase(baseline.attempts());
        Map<String, List<EvalReport.AttemptReport>> currByCase = groupByCase(current.attempts());

        Set<String> allCaseIds = new TreeSet<>();
        allCaseIds.addAll(baseByCase.keySet());
        allCaseIds.addAll(currByCase.keySet());

        List<CaseDelta> commonCases = new ArrayList<>();
        List<CaseDelta> improvedCases = new ArrayList<>();
        List<CaseDelta> regressedCases = new ArrayList<>();
        List<ChangedCaseInfo> changedCases = new ArrayList<>();
        List<String> addedCases = new ArrayList<>();
        List<String> removedCases = new ArrayList<>();

        List<PerCaseStats> commonBaseStats = new ArrayList<>();
        List<PerCaseStats> commonCurrStats = new ArrayList<>();
        List<EvalReport.AttemptReport> commonBaseAttempts = new ArrayList<>();
        List<EvalReport.AttemptReport> commonCurrAttempts = new ArrayList<>();

        // 双方均成功的可比子集
        List<String> bothPassedCaseIds = new ArrayList<>();
        List<PerCaseStats> bothPassedBaseStats = new ArrayList<>();
        List<PerCaseStats> bothPassedCurrStats = new ArrayList<>();
        int bothPassedBaseAttempts = 0;
        int bothPassedCurrAttempts = 0;

        for (String caseId : allCaseIds) {
            List<EvalReport.AttemptReport> baseAttempts = baseByCase.get(caseId);
            List<EvalReport.AttemptReport> currAttempts = currByCase.get(caseId);
            if (baseAttempts == null) {
                addedCases.add(caseId);
                continue;
            }
            if (currAttempts == null) {
                removedCases.add(caseId);
                continue;
            }
            String baseVersion = normalize(baseAttempts.getFirst().caseVersion());
            String currVersion = normalize(currAttempts.getFirst().caseVersion());
            if (!baseVersion.equals(currVersion)) {
                changedCases.add(new ChangedCaseInfo(caseId, baseVersion, currVersion));
                continue;
            }

            PerCaseStats bStats = aggregateCase(caseId, baseVersion, baseAttempts);
            PerCaseStats cStats = aggregateCase(caseId, currVersion, currAttempts);
            commonBaseStats.add(bStats);
            commonCurrStats.add(cStats);
            commonBaseAttempts.addAll(baseAttempts);
            commonCurrAttempts.addAll(currAttempts);

            CaseDelta delta = buildCaseDelta(bStats, cStats);
            commonCases.add(delta);
            if ("IMPROVED".equals(delta.classification())) {
                improvedCases.add(delta);
            } else if ("REGRESSED".equals(delta.classification())
                || ("MIXED".equals(delta.classification()) && !delta.regressedCriteria().isEmpty())) {
                regressedCases.add(delta);
                if ("MIXED".equals(delta.classification()) && !delta.improvedCriteria().isEmpty()) {
                    improvedCases.add(delta);
                }
            }

            List<EvalReport.AttemptReport> bPassed =
                baseAttempts.stream().filter(a -> a.verdict() == EvalReport.Verdict.PASS).toList();
            List<EvalReport.AttemptReport> cPassed =
                currAttempts.stream().filter(a -> a.verdict() == EvalReport.Verdict.PASS).toList();
            if (!bPassed.isEmpty() && !cPassed.isEmpty()) {
                bothPassedCaseIds.add(caseId);
                bothPassedBaseAttempts += bPassed.size();
                bothPassedCurrAttempts += cPassed.size();
                bothPassedBaseStats.add(aggregateCase(caseId, baseVersion, bPassed));
                bothPassedCurrStats.add(aggregateCase(caseId, currVersion, cPassed));
            }
        }

        BothPassedEfficiency bothPassed =
            new BothPassedEfficiency(
                bothPassedCaseIds.size(),
                List.copyOf(bothPassedCaseIds),
                bothPassedBaseAttempts,
                bothPassedCurrAttempts,
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgRounds, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgWallClockMs, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgTtftMs, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgModelTimeMs, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgToolTimeMs, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgTotalTokens, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.avgCost, 1.0),
                pairedDelta(bothPassedBaseStats, bothPassedCurrStats, s -> s.toolSuccessRate, 100.0));

        return new ComparisonReport(
            true,
            selectionMode,
            baseline.meta().batchId(),
            baseline.meta().experimentName(),
            reason,
            configDiffs,
            commonCases.size(),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.passRate, 100.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.criteriaPassRate, 100.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgRounds, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgToolCalls, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgWallClockMs, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgTtftMs, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.toolSuccessRate, 100.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgPromptTokens, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgCompletionTokens, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgReasoningTokens, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgCachedTokens, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.cacheHitRate, 100.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgTotalTokens, 1.0),
            pairedDelta(commonBaseStats, commonCurrStats, s -> s.avgCost, 1.0),
            bothPassed,
            commonCases,
            improvedCases,
            regressedCases,
            changedCases,
            addedCases,
            removedCases,
            diffTools(commonBaseAttempts, commonCurrAttempts),
            extractErrors(baseline.attempts()),
            extractErrors(current.attempts()));
    }

    private static CaseDelta buildCaseDelta(PerCaseStats base, PerCaseStats curr) {
        Double passDeltaPp =
            base.passRate != null && curr.passRate != null
                ? (curr.passRate - base.passRate) * 100.0
                : null;
        Double criteriaDeltaPp =
            base.criteriaPassRate != null && curr.criteriaPassRate != null
                ? (curr.criteriaPassRate - base.criteriaPassRate) * 100.0
                : null;

        Set<String> allCriteriaIds = new LinkedHashSet<>();
        allCriteriaIds.addAll(base.criterionRates.keySet());
        allCriteriaIds.addAll(curr.criterionRates.keySet());

        List<CriterionTransition> improved = new ArrayList<>();
        List<CriterionTransition> regressed = new ArrayList<>();
        for (String id : allCriteriaIds) {
            CriterionAcc b = base.criterionRates.get(id);
            CriterionAcc c = curr.criterionRates.get(id);
            Double bRate = b == null ? null : b.rate();
            Double cRate = c == null ? null : c.rate();
            String name = c != null ? c.name : (b != null ? b.name : id);
            String summary = c != null && c.lastFailure != null ? c.lastFailure : "";
            if (bRate != null && cRate != null) {
                if (cRate - bRate > EPS) {
                    improved.add(new CriterionTransition(id, name, bRate, cRate, summary));
                } else if (bRate - cRate > EPS) {
                    regressed.add(new CriterionTransition(id, name, bRate, cRate, summary));
                }
            }
        }

        String classification;
        if (passDeltaPp == null && criteriaDeltaPp == null) {
            classification = "NO_VALID_DATA";
        } else if (passDeltaPp != null && passDeltaPp > EPS) {
            classification = regressed.isEmpty() ? "IMPROVED" : "MIXED";
        } else if (passDeltaPp != null && passDeltaPp < -EPS) {
            classification = "REGRESSED";
        } else if (criteriaDeltaPp != null && criteriaDeltaPp > EPS) {
            classification = regressed.isEmpty() ? "IMPROVED" : "MIXED";
        } else if (criteriaDeltaPp != null && criteriaDeltaPp < -EPS) {
            classification = "REGRESSED";
        } else if (!improved.isEmpty() && !regressed.isEmpty()) {
            classification = "MIXED";
        } else if (!improved.isEmpty()) {
            classification = "IMPROVED";
        } else if (!regressed.isEmpty()) {
            classification = "REGRESSED";
        } else {
            classification = "UNCHANGED";
        }

        return new CaseDelta(
            curr.caseId,
            curr.caseVersion,
            classification,
            base.validAttempts,
            curr.validAttempts,
            base.errored,
            curr.errored,
            base.passRate,
            curr.passRate,
            passDeltaPp,
            base.criteriaPassRate,
            curr.criteriaPassRate,
            criteriaDeltaPp,
            base.avgRounds,
            curr.avgRounds,
            base.avgWallClockMs,
            curr.avgWallClockMs,
            base.avgTtftMs,
            curr.avgTtftMs,
            base.toolSuccessRate,
            curr.toolSuccessRate,
            base.avgTotalTokens,
            curr.avgTotalTokens,
            improved,
            regressed);
    }

    private static MetricDelta pairedDelta(
        List<PerCaseStats> baseList,
        List<PerCaseStats> currList,
        Function<PerCaseStats, Double> extractor,
        double scale) {
        double baseSum = 0.0;
        double currSum = 0.0;
        int paired = 0;
        int missingBase = 0;
        int missingCurr = 0;
        for (int i = 0; i < baseList.size(); i++) {
            Double b = extractor.apply(baseList.get(i));
            Double c = extractor.apply(currList.get(i));
            if (b == null) missingBase++;
            if (c == null) missingCurr++;
            if (b != null && c != null) {
                baseSum += b * scale;
                currSum += c * scale;
                paired++;
            }
        }
        if (paired == 0) {
            return new MetricDelta(null, null, null, 0, missingBase, missingCurr);
        }
        double bAvg = baseSum / paired;
        double cAvg = currSum / paired;
        return new MetricDelta(bAvg, cAvg, cAvg - bAvg, paired, missingBase, missingCurr);
    }

    private static List<ToolDelta> diffTools(
        List<EvalReport.AttemptReport> baseAttempts, List<EvalReport.AttemptReport> currAttempts) {
        Map<String, ToolAgg> baseMap = aggregateTools(baseAttempts);
        Map<String, ToolAgg> currMap = aggregateTools(currAttempts);
        Set<String> tools = new TreeSet<>();
        tools.addAll(baseMap.keySet());
        tools.addAll(currMap.keySet());

        List<ToolDelta> diffs = new ArrayList<>();
        for (String tool : tools) {
            ToolAgg b = baseMap.getOrDefault(tool, ToolAgg.EMPTY);
            ToolAgg c = currMap.getOrDefault(tool, ToolAgg.EMPTY);
            Double bRate = b.successRate();
            Double cRate = c.successRate();
            Double rateDeltaPp =
                bRate != null && cRate != null ? (cRate - bRate) * 100.0 : null;
            Double bDur = b.avgDurationMs();
            Double cDur = c.avgDurationMs();
            Double durDelta = bDur != null && cDur != null ? cDur - bDur : null;
            diffs.add(
                new ToolDelta(
                    tool, b.total, c.total, bRate, cRate, rateDeltaPp, bDur, cDur, durDelta));
        }
        return diffs;
    }

    private static Map<String, ToolAgg> aggregateTools(List<EvalReport.AttemptReport> attempts) {
        Map<String, ToolAgg> map = new TreeMap<>();
        for (EvalReport.AttemptReport attempt : attempts) {
            if (attempt.verdict() == EvalReport.Verdict.ERROR || attempt.toolStats() == null) {
                continue;
            }
            for (EvalToolStats.ToolStat stat : attempt.toolStats()) {
                ToolAgg acc = map.computeIfAbsent(stat.tool(), ignored -> new ToolAgg());
                acc.total += stat.total();
                acc.succeeded += stat.succeeded();
                acc.failed += stat.failed();
                if (stat.totalDurationMs() != null && stat.durationSamples() > 0) {
                    acc.totalDurationMs += stat.totalDurationMs();
                    acc.durationSamples += stat.durationSamples();
                }
            }
        }
        return map;
    }

    private static PerCaseStats aggregateCase(
        String caseId, String caseVersion, List<EvalReport.AttemptReport> attempts) {
        List<EvalReport.AttemptReport> valid =
            attempts.stream().filter(a -> a.verdict() != EvalReport.Verdict.ERROR).toList();
        int errored = attempts.size() - valid.size();
        int passed = (int) valid.stream().filter(a -> a.verdict() == EvalReport.Verdict.PASS).count();
        Double passRate = valid.isEmpty() ? null : (double) passed / valid.size();

        Double criteriaPassRate = avgNullable(valid, EvalReport.AttemptReport::criteriaPassRate);
        Double avgRounds =
            avgNullable(valid, a -> a.rounds() == null ? null : a.rounds().doubleValue());
        Double avgToolCalls =
            valid.isEmpty()
                ? null
                : valid.stream().mapToInt(EvalReport.AttemptReport::toolCalls).average().orElse(0.0);
        Double avgWall =
            valid.isEmpty()
                ? null
                : valid.stream().mapToLong(EvalReport.AttemptReport::wallClockMs).average().orElse(0.0);
        Double avgTtft =
            avgNullable(valid, a -> a.ttftMs() == null ? null : a.ttftMs().doubleValue());
        Double avgModel =
            avgNullable(valid, a -> a.modelTimeMs() == null ? null : a.modelTimeMs().doubleValue());
        Double avgTool =
            avgNullable(valid, a -> a.toolTimeMs() == null ? null : a.toolTimeMs().doubleValue());
        Double avgPrompt =
            avgNullable(valid, a -> a.promptTokens() == null ? null : a.promptTokens().doubleValue());
        Double avgCompletion =
            avgNullable(
                valid, a -> a.completionTokens() == null ? null : a.completionTokens().doubleValue());
        Double avgReasoning =
            avgNullable(
                valid, a -> a.reasoningTokens() == null ? null : a.reasoningTokens().doubleValue());
        Double avgCached =
            avgNullable(valid, a -> a.cachedTokens() == null ? null : a.cachedTokens().doubleValue());
        long promptSum =
            valid.stream()
                .filter(a -> a.promptTokens() != null)
                .mapToLong(EvalReport.AttemptReport::promptTokens)
                .sum();
        long cachedSum =
            valid.stream()
                .filter(a -> a.promptTokens() != null)
                .mapToLong(a -> a.cachedTokens() == null ? 0L : a.cachedTokens())
                .sum();
        Double cacheHitRate = promptSum > 0L ? (double) cachedSum / promptSum : null;
        Double avgTotalTokens =
            avgNullable(
                valid,
                a ->
                    a.promptTokens() == null && a.completionTokens() == null
                        ? null
                        : (double)
                            ((a.promptTokens() == null ? 0L : a.promptTokens())
                                + (a.completionTokens() == null ? 0L : a.completionTokens())));
        Double avgCost = avgNullable(valid, EvalReport.AttemptReport::estimatedCost);

        int toolSucceeded = valid.stream().mapToInt(EvalReport.AttemptReport::toolSucceeded).sum();
        int toolFailed = valid.stream().mapToInt(EvalReport.AttemptReport::toolFailed).sum();
        int decided = toolSucceeded + toolFailed;
        Double toolSuccessRate = decided == 0 ? null : (double) toolSucceeded / decided;

        Map<String, CriterionAcc> criterionMap = new LinkedHashMap<>();
        for (EvalReport.AttemptReport attempt : valid) {
            if (attempt.criteria() == null) continue;
            for (EvalReport.CriterionResult c : attempt.criteria()) {
                CriterionAcc acc =
                    criterionMap.computeIfAbsent(c.id(), ignored -> new CriterionAcc(c.name()));
                acc.total++;
                if (c.status() == EvalReport.CriterionStatus.PASS) {
                    acc.passed++;
                } else {
                    acc.lastFailure = c.summary();
                }
            }
        }

        return new PerCaseStats(
            caseId,
            caseVersion,
            valid.size(),
            errored,
            passRate,
            criteriaPassRate,
            avgRounds,
            avgToolCalls,
            avgWall,
            avgTtft,
            avgModel,
            avgTool,
            toolSuccessRate,
            avgPrompt,
            avgCompletion,
            avgReasoning,
            avgCached,
            cacheHitRate,
            avgTotalTokens,
            avgCost,
            criterionMap);
    }

    private static Double avgNullable(
        List<EvalReport.AttemptReport> list, Function<EvalReport.AttemptReport, Double> fn) {
        double sum = 0.0;
        int count = 0;
        for (EvalReport.AttemptReport item : list) {
            Double value = fn.apply(item);
            if (value != null) {
                sum += value;
                count++;
            }
        }
        return count == 0 ? null : sum / count;
    }

    private static List<ConfigDiff> diffConfig(
        EvalReport.BatchMeta baseline, EvalReport.BatchMeta current) {
        List<ConfigDiff> diffs = new ArrayList<>();
        compareField(diffs, "experimentName", baseline.experimentName(), current.experimentName());
        compareField(diffs, "experimentNotes", baseline.experimentNotes(), current.experimentNotes());
        compareField(diffs, "codeVersion", baseline.codeVersion(), current.codeVersion());
        compareField(diffs, "codeDirty", stringOf(baseline.codeDirty()), stringOf(current.codeDirty()));
        compareField(diffs, "promptVersion", baseline.promptVersion(), current.promptVersion());
        compareField(diffs, "toolVersion", baseline.toolVersion(), current.toolVersion());
        compareField(diffs, "model", baseline.model(), current.model());
        compareField(diffs, "profileName", baseline.profileName(), current.profileName());
        compareField(diffs, "baseUrl", baseline.baseUrl(), current.baseUrl());

        Map<String, Object> bCfg = baseline.config() == null ? Map.of() : baseline.config();
        Map<String, Object> cCfg = current.config() == null ? Map.of() : current.config();
        Set<String> keys = new TreeSet<>();
        keys.addAll(bCfg.keySet());
        keys.addAll(cCfg.keySet());
        for (String key : keys) {
            compareField(diffs, "config." + key, stringOf(bCfg.get(key)), stringOf(cCfg.get(key)));
        }
        return diffs;
    }

    private static void compareField(
        List<ConfigDiff> diffs, String field, String baseVal, String currVal) {
        String b = baseVal == null ? "" : baseVal;
        String c = currVal == null ? "" : currVal;
        if (!Objects.equals(b, c)) {
            diffs.add(new ConfigDiff(field, baseVal, currVal));
        }
    }

    private static boolean sameRunBudget(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> left = a == null ? Map.of() : a;
        Map<String, Object> right = b == null ? Map.of() : b;
        return Objects.equals(stringOf(left.get("maxRounds")), stringOf(right.get("maxRounds")))
            && Objects.equals(
                stringOf(left.get("timeoutOverride")), stringOf(right.get("timeoutOverride")));
    }

    private static Map<String, String> caseVersions(List<EvalReport.AttemptReport> attempts) {
        Map<String, String> versions = new LinkedHashMap<>();
        if (attempts == null) return versions;
        for (EvalReport.AttemptReport a : attempts) {
            versions.putIfAbsent(a.caseId(), normalize(a.caseVersion()));
        }
        return versions;
    }

    private static int countMatchingVersions(Map<String, String> a, Map<String, String> b) {
        int count = 0;
        for (Map.Entry<String, String> entry : a.entrySet()) {
            String other = b.get(entry.getKey());
            if (other != null && other.equals(entry.getValue())) {
                count++;
            }
        }
        return count;
    }

    private static Map<String, List<EvalReport.AttemptReport>> groupByCase(
        List<EvalReport.AttemptReport> attempts) {
        Map<String, List<EvalReport.AttemptReport>> map = new LinkedHashMap<>();
        if (attempts == null) return map;
        for (EvalReport.AttemptReport attempt : attempts) {
            map.computeIfAbsent(attempt.caseId(), ignored -> new ArrayList<>()).add(attempt);
        }
        return map;
    }

    private static List<EvalReport.ErroredAttemptRef> extractErrors(
        List<EvalReport.AttemptReport> attempts) {
        if (attempts == null) return List.of();
        return attempts.stream()
            .filter(a -> a.verdict() == EvalReport.Verdict.ERROR)
            .sorted(
                Comparator.comparing(EvalReport.AttemptReport::caseId)
                    .thenComparingInt(EvalReport.AttemptReport::attempt))
            .map(
                a ->
                    new EvalReport.ErroredAttemptRef(
                        a.caseId(),
                        a.attempt(),
                        a.failureCategory(),
                        a.failureSummary(),
                        a.evidencePath()))
            .toList();
    }

    private static String normalize(String s) {
        return s == null ? "" : s.trim();
    }

    private static String stringOf(Object obj) {
        return obj == null ? null : String.valueOf(obj);
    }

    private static final class CriterionAcc {
        final String name;
        int passed;
        int total;
        String lastFailure;

        CriterionAcc(String name) {
            this.name = name;
        }

        double rate() {
            return total == 0 ? 0.0 : (double) passed / total;
        }
    }

    private static final class ToolAgg {
        static final ToolAgg EMPTY = new ToolAgg();
        int total;
        int succeeded;
        int failed;
        long totalDurationMs;
        int durationSamples;

        Double successRate() {
            int decided = succeeded + failed;
            return decided == 0 ? null : (double) succeeded / decided;
        }

        Double avgDurationMs() {
            return durationSamples == 0 ? null : (double) totalDurationMs / durationSamples;
        }
    }

    private record PerCaseStats(
        String caseId,
        String caseVersion,
        int validAttempts,
        int errored,
        Double passRate,
        Double criteriaPassRate,
        Double avgRounds,
        Double avgToolCalls,
        Double avgWallClockMs,
        Double avgTtftMs,
        Double avgModelTimeMs,
        Double avgToolTimeMs,
        Double toolSuccessRate,
        Double avgPromptTokens,
        Double avgCompletionTokens,
        Double avgReasoningTokens,
        Double avgCachedTokens,
        Double cacheHitRate,
        Double avgTotalTokens,
        Double avgCost,
        Map<String, CriterionAcc> criterionRates) {}
}
