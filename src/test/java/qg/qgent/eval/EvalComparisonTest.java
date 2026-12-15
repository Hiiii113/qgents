package qg.qgent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalComparisonTest {

    @Test
    void reportsNoBaselineReasonOnFirstBatchAndWhenCandidatesNotComparable() {
        EvalComparison.BatchSnapshot current =
            new EvalComparison.BatchSnapshot(
                meta("b-curr", "exp-1", "deepseek-chat", "sha1", "p1", "t1", Map.of("maxRounds", 30, "timeoutOverride", 180)),
                List.of(attempt("b-curr", "case-a", "v1", 1, EvalReport.Verdict.PASS, 4, 4, 0, 2, 1000L, 200L, 500L, 100L, 1, 0, 0, 0.01)));

        // 1. 首次运行，无历史批次
        EvalComparison.SelectionResult first = EvalComparison.selectBaseline(current, List.of());
        assertThat(first.selected()).isNull();
        assertThat(first.mode()).isEqualTo("NONE");
        assertThat(first.reason()).contains("尚无已完成的历史批次");

        EvalComparison.ComparisonReport noBase = EvalComparison.noBaseline(current, first.reason());
        EvalReport.SuiteReport suite = EvalReportSummary.summarize(current.meta(), current.attempts(), noBase);
        String md = EvalReportRenderer.renderMarkdown(suite, null);
        assertThat(md).contains("无可比基线").contains(first.reason());

        // 2. 只有不同模型批次 -> 不可比
        EvalComparison.BatchSnapshot otherModel =
            new EvalComparison.BatchSnapshot(
                meta("b-other", "exp-0", "gpt-4o-mini", "sha0", "p0", "t0", Map.of("maxRounds", 30, "timeoutOverride", 180)),
                List.of(attempt("b-other", "case-a", "v1", 1, EvalReport.Verdict.PASS, 4, 4, 0, 2, 1000L, 200L, 500L, 100L, 1, 0, 0, 0.01)));
        assertThat(EvalComparison.selectBaseline(current, List.of(otherModel)).selected()).isNull();

        // 3. 同模型但预算不同（maxRounds 不同）-> 不可比
        EvalComparison.BatchSnapshot diffBudget =
            new EvalComparison.BatchSnapshot(
                meta("b-budget", "exp-0", "deepseek-chat", "sha0", "p0", "t0", Map.of("maxRounds", 10, "timeoutOverride", 180)),
                List.of(attempt("b-budget", "case-a", "v1", 1, EvalReport.Verdict.PASS, 4, 4, 0, 2, 1000L, 200L, 500L, 100L, 1, 0, 0, 0.01)));
        EvalComparison.SelectionResult budgetMiss = EvalComparison.selectBaseline(current, List.of(diffBudget));
        assertThat(budgetMiss.selected()).isNull();
        assertThat(budgetMiss.reason()).contains("运行预算不一致");

        // 4. 同模型同预算但题目版本都变了 -> 不可比
        EvalComparison.BatchSnapshot diffVer =
            new EvalComparison.BatchSnapshot(
                meta("b-ver", "exp-0", "deepseek-chat", "sha0", "p0", "t0", Map.of("maxRounds", 30, "timeoutOverride", 180)),
                List.of(attempt("b-ver", "case-a", "v0", 1, EvalReport.Verdict.PASS, 4, 4, 0, 2, 1000L, 200L, 500L, 100L, 1, 0, 0, 0.01)));
        assertThat(EvalComparison.selectBaseline(current, List.of(diffVer)).selected()).isNull();

        // 5. 最近可比批次排在前面时自动选中它
        EvalComparison.BatchSnapshot comparableOlder =
            new EvalComparison.BatchSnapshot(
                meta("b-old", "exp-old", "deepseek-chat", "sha0", "p0", "t0", Map.of("maxRounds", 30, "timeoutOverride", 180)),
                List.of(attempt("b-old", "case-a", "v1", 1, EvalReport.Verdict.FAIL, 1, 4, 0, 3, 1500L, 300L, 600L, 100L, 1, 1, 0, 0.02)));
        EvalComparison.BatchSnapshot comparableLatest =
            new EvalComparison.BatchSnapshot(
                meta("b-latest", "exp-latest", "deepseek-chat", "sha0", "p0", "t0", Map.of("maxRounds", 30, "timeoutOverride", 180)),
                List.of(attempt("b-latest", "case-a", "v1", 1, EvalReport.Verdict.FAIL, 2, 4, 0, 3, 1400L, 250L, 550L, 100L, 2, 0, 0, 0.015)));
        EvalComparison.SelectionResult picked =
            EvalComparison.selectBaseline(current, List.of(diffBudget, comparableLatest, comparableOlder));
        assertThat(picked.selected()).isNotNull();
        assertThat(picked.selected().meta().batchId()).isEqualTo("b-latest");
        assertThat(picked.mode()).isEqualTo("AUTO");
    }

    @Test
    void comparesTwoBatchesWithCommonChangedDifferentRepeatsErrorsAndBothPassedEfficiency() {
        Map<String, Object> baseCfg = Map.of("maxRounds", 30, "timeoutOverride", 180, "temperature", 0.2);
        Map<String, Object> currCfg = Map.of("maxRounds", 30, "timeoutOverride", 180, "temperature", 0.1);

        // Batch 1 (baseline):
        // - monthly-report (v1): 1 attempt, FAIL, 1/4 criteria pass (c4 only)
        // - recall (v1): 2 attempts -> 1 PASS (rounds=4, wall=2000, ttft=400, tokens=1200), 1 TIMEOUT (rounds=10, wall=9000, ttft=null, tokens=null) -> passRate=50%
        // - csv (v1): 1 attempt, PASS -> will regress in batch 2
        // - discount (v1): will change version to v2 in batch 2
        // - removed-case (v1): only in batch 1
        EvalComparison.BatchSnapshot baseline =
            new EvalComparison.BatchSnapshot(
                meta("batch-1", "prompt-v1", "deepseek-chat", "aaa111", "prompt-1", "tools-1", baseCfg),
                List.of(
                    monthlyAttempt("batch-1", 1, 1),
                    attempt("batch-1", "recall", "v1", 1, EvalReport.Verdict.PASS, 2, 2, 0, 4, 2000L, 400L, 1000L, 200L, 2, 0, 0, 0.01),
                    attempt("batch-1", "recall", "v1", 2, EvalReport.Verdict.TIMEOUT, 0, 2, 2, 10, 9000L, null, null, null, 0, 1, 1, null),
                    attempt("batch-1", "csv", "v1", 1, EvalReport.Verdict.PASS, 2, 2, 0, 3, 1500L, 300L, 800L, 200L, 2, 0, 0, 0.008),
                    attempt("batch-1", "discount", "v1", 1, EvalReport.Verdict.FAIL, 1, 4, 0, 5, 3000L, 300L, 900L, 200L, 1, 1, 0, 0.01),
                    attempt("batch-1", "removed-case", "v1", 1, EvalReport.Verdict.PASS, 1, 1, 0, 1, 500L, 100L, 200L, 50L, 1, 0, 0, 0.002)));

        // Batch 2 (current):
        // - monthly-report (v1): 2 attempts (different repeat!), BOTH FAIL, 3/4 criteria pass (c2,c3,c4) -> 整题仍 0%，验收点 +50pp，进入 improvedCases!
        // - recall (v1): 3 attempts -> 2 PASS (rounds=2, wall=1000, ttft=200, tokens=600) + 1 ERROR (excluded from valid denominator!) -> valid=2, passRate=100% (+50pp)
        // - csv (v1): 1 attempt, FAIL (0/2 criteria) -> regressed (-100pp)
        // - discount (v2): CHANGED version -> excluded from common cases!
        // - added-case (v1): NEW case -> excluded from common cases!
        EvalComparison.BatchSnapshot current =
            new EvalComparison.BatchSnapshot(
                meta("batch-2", "prompt-v2", "deepseek-chat", "bbb222", "prompt-2", "tools-1", currCfg),
                List.of(
                    monthlyAttempt("batch-2", 1, 3),
                    monthlyAttempt("batch-2", 2, 3),
                    attempt("batch-2", "recall", "v1", 1, EvalReport.Verdict.PASS, 2, 2, 0, 2, 1000L, 200L, 500L, 100L, 2, 0, 0, 0.005),
                    attempt("batch-2", "recall", "v1", 2, EvalReport.Verdict.PASS, 2, 2, 0, 2, 1000L, 200L, 500L, 100L, 2, 0, 0, 0.005),
                    errorAttempt("batch-2", "recall", "v1", 3, "ENVIRONMENT_ERROR", "docker socket refused"),
                    attempt("batch-2", "csv", "v1", 1, EvalReport.Verdict.FAIL, 0, 2, 0, 5, 2500L, 350L, 900L, 300L, 1, 1, 0, 0.012),
                    attempt("batch-2", "discount", "v2", 1, EvalReport.Verdict.PASS, 4, 4, 0, 2, 1200L, 200L, 600L, 100L, 2, 0, 0, 0.006),
                    attempt("batch-2", "added-case", "v1", 1, EvalReport.Verdict.PASS, 1, 1, 0, 1, 800L, 150L, 300L, 100L, 1, 0, 0, 0.003)));

        EvalComparison.ComparisonReport cmp =
            EvalComparison.compare(current, baseline, "AUTO", "自动选择 batch-1");

        assertThat(cmp.hasBaseline()).isTrue();
        // 共同可比题目只有 monthly-report、recall、csv（3 道），discount 版本变更被剥离
        assertThat(cmp.commonCaseCount()).isEqualTo(3);
        assertThat(cmp.changedCases())
            .singleElement()
            .satisfies(ch -> {
                assertThat(ch.caseId()).isEqualTo("discount");
                assertThat(ch.baselineVersion()).isEqualTo("v1");
                assertThat(ch.currentVersion()).isEqualTo("v2");
            });
        assertThat(cmp.addedCases()).containsExactly("added-case");
        assertThat(cmp.removedCases()).containsExactly("removed-case");
        assertThat(cmp.currentErrors())
            .singleElement()
            .satisfies(err -> {
                assertThat(err.caseId()).isEqualTo("recall");
                assertThat(err.attempt()).isEqualTo(3);
                assertThat(err.failureCategory()).isEqualTo("ENVIRONMENT_ERROR");
            });

        // 配置与实验变量差异必须列出
        assertThat(cmp.configDiffs())
            .extracting(EvalComparison.ConfigDiff::field)
            .contains("experimentName", "codeVersion", "promptVersion", "config.temperature");

        // 共同题等权通过率：
        // baseline: monthly=0%, recall=50% (1/2, timeout计未通过), csv=100% -> avg = 50.0%
        // current:  monthly=0%, recall=100% (2/2 valid, ERROR不计入分母), csv=0% -> avg = 33.333%
        assertThat(cmp.passRatePp().pairedCases()).isEqualTo(3);
        assertThat(cmp.passRatePp().baseline()).isCloseTo(50.0, offset(0.01));
        assertThat(cmp.passRatePp().current()).isCloseTo(33.333, offset(0.01));
        assertThat(cmp.passRatePp().delta()).isCloseTo(-16.667, offset(0.01));

        // 改善与回退清单：monthly-report 虽然整题 0% -> 0%，但验收点 25% -> 75% (+50 pp)，必须识别为改善！
        assertThat(cmp.improvedCases())
            .anySatisfy(c -> {
                assertThat(c.caseId()).isEqualTo("monthly-report");
                assertThat(c.passRateDeltaPp()).isCloseTo(0.0, offset(0.01));
                assertThat(c.criteriaPassRateDeltaPp()).isCloseTo(50.0, offset(0.01));
                assertThat(c.improvedCriteria())
                    .extracting(EvalComparison.CriterionTransition::criterionId)
                    .containsExactlyInAnyOrder(
                        "coding.hidden.rate_effective_on_boundary",
                        "coding.hidden.rate_without_earlier_version");
            })
            .anySatisfy(c -> {
                assertThat(c.caseId()).isEqualTo("recall");
                assertThat(c.baselineValidAttempts()).isEqualTo(2);
                assertThat(c.currentValidAttempts()).isEqualTo(2);
                assertThat(c.currentErrored()).isEqualTo(1);
                assertThat(c.passRateDeltaPp()).isCloseTo(50.0, offset(0.01));
            });
        assertThat(cmp.regressedCases())
            .extracting(EvalComparison.CaseDelta::caseId)
            .containsExactly("csv");

        // 双方均通过的可比效率子集：只有 recall（batch-1 有 1 次 PASS，batch-2 有 2 次 PASS）
        // 比较只用 PASS 尝试（不混入 batch-1 的 TIMEOUT 尝试）：rounds 4 -> 2 (-2), wall 2000 -> 1000 (-1000), tokens 1200 -> 600 (-600)
        assertThat(cmp.bothPassedEfficiency().caseCount()).isEqualTo(1);
        assertThat(cmp.bothPassedEfficiency().caseIds()).containsExactly("recall");
        assertThat(cmp.bothPassedEfficiency().baselinePassedAttempts()).isEqualTo(1);
        assertThat(cmp.bothPassedEfficiency().currentPassedAttempts()).isEqualTo(2);
        assertThat(cmp.bothPassedEfficiency().avgRounds().baseline()).isCloseTo(4.0, offset(0.01));
        assertThat(cmp.bothPassedEfficiency().avgRounds().current()).isCloseTo(2.0, offset(0.01));
        assertThat(cmp.bothPassedEfficiency().avgWallClockMs().delta()).isCloseTo(-1000.0, offset(0.01));
        assertThat(cmp.bothPassedEfficiency().avgTotalTokens().delta()).isCloseTo(-600.0, offset(0.01));

        // 工具调用次数与缓存命中率对比（#76 报告必需指标）
        assertThat(cmp.avgToolCalls()).isNotNull();
        assertThat(cmp.avgToolCalls().pairedCases()).isEqualTo(3);
        assertThat(cmp.cacheHitRatePp()).isNotNull();
        assertThat(cmp.cacheHitRatePp().pairedCases()).isEqualTo(3);
        assertThat(cmp.cacheHitRatePp().baseline()).isCloseTo(50.0, offset(0.01));
        assertThat(cmp.cacheHitRatePp().current()).isCloseTo(50.0, offset(0.01));

        // 汇总与 Markdown 渲染必须包含所有关键段
        EvalReport.SuiteReport suite = EvalReportSummary.summarize(current.meta(), current.attempts(), cmp);
        assertThat(suite.errored()).isEqualTo(1);
        assertThat(suite.validAttempts()).isEqualTo(7);
        String md = EvalReportRenderer.renderMarkdown(suite, null);
        assertThat(md)
            .contains("Baseline Comparison")
            .contains("Avg Tool Calls")
            .contains("Cache Hit Rate (%)")
            .contains("Tool Usage Diffs")
            .contains("Both-Passed Efficiency Subset")
            .contains("Improved Cases")
            .contains("coding.hidden.rate_effective_on_boundary")
            .contains("Regressed Cases")
            .contains("Non-Comparable Scope Changes")
            .contains("Errored Attempts")
            .contains("小样本仅报告观测变化");
    }

    private static EvalReport.BatchMeta meta(
        String batchId,
        String exp,
        String model,
        String codeVer,
        String promptVer,
        String toolVer,
        Map<String, Object> config) {
        return new EvalReport.BatchMeta(
            batchId, exp, "notes", codeVer, false, promptVer, toolVer, model, model, "https://api.example.com", "USD", config);
    }

    private static EvalReport.AttemptReport monthlyAttempt(String batchId, int attemptNo, int passCount) {
        List<EvalReport.CriterionResult> criteria =
            List.of(
                new EvalReport.CriterionResult(
                    "coding.hidden.utc_month_boundary", "coding", "utc_month_boundary",
                    EvalReport.CriterionStatus.FAIL, true, "wrong month"),
                new EvalReport.CriterionResult(
                    "coding.hidden.rate_effective_on_boundary", "coding", "rate_effective_on_boundary",
                    passCount >= 2 ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL, true, "rate"),
                new EvalReport.CriterionResult(
                    "coding.hidden.rate_without_earlier_version", "coding", "rate_without_earlier_version",
                    passCount >= 3 ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL, true, "first rate"),
                new EvalReport.CriterionResult(
                    "coding.hidden.cache_key_and_month_isolation", "coding", "cache_key_and_month_isolation",
                    EvalReport.CriterionStatus.PASS, true, "ok"));
        return new EvalReport.AttemptReport(
            batchId,
            null,
            "monthly-report",
            "v1",
            "coding",
            attemptNo,
            100L + attemptNo,
            List.of(100L + attemptNo),
            "SUCCEEDED",
            EvalReport.Verdict.FAIL,
            "HIDDEN_TEST_FAILED",
            "partial",
            "deepseek-chat",
            "https://api.example.com",
            "sha",
            "p",
            "t",
            2000L,
            250L,
            1500L,
            300L,
            4,
            3,
            3,
            0,
            0,
            1.0,
            List.of(new EvalToolStats.ToolStat("edit_file", 3, 3, 0, 0, 1.0, 300L, 100.0, 3)),
            1000L,
            500L,
            0.5,
            300L,
            0L,
            0.01,
            "USD",
            "partial fix",
            passCount,
            4 - passCount,
            0,
            4,
            passCount / 4.0,
            criteria,
            List.of(new EvalReport.CheckResult("coding", false, "partial")),
            List.of("[FAIL] coding: partial"),
            batchId + "/monthly-report/attempt-" + attemptNo + ".json");
    }

    private static EvalReport.AttemptReport attempt(
        String batchId,
        String caseId,
        String caseVersion,
        int attemptNo,
        EvalReport.Verdict verdict,
        int cPass,
        int cTotal,
        int cNotRun,
        Integer rounds,
        long wallMs,
        Long ttftMs,
        Long promptTokens,
        Long completionTokens,
        int toolOk,
        int toolFail,
        int toolUndet,
        Double cost) {
        int cFail = Math.max(0, cTotal - cPass - cNotRun);
        int toolTotal = toolOk + toolFail + toolUndet;
        int decided = toolOk + toolFail;
        Double sr = decided == 0 ? null : (double) toolOk / decided;
        return new EvalReport.AttemptReport(
            batchId,
            null,
            caseId,
            caseVersion,
            "memory",
            attemptNo,
            200L + attemptNo,
            List.of(200L + attemptNo),
            verdict == EvalReport.Verdict.TIMEOUT ? "CANCELLED" : "SUCCEEDED",
            verdict,
            verdict == EvalReport.Verdict.PASS ? null : verdict.name(),
            null,
            "deepseek-chat",
            "https://api.example.com",
            "sha",
            "p",
            "t",
            wallMs,
            ttftMs,
            wallMs / 2,
            100L,
            rounds,
            toolTotal,
            toolOk,
            toolFail,
            toolUndet,
            sr,
            toolTotal == 0
                ? List.of()
                : List.of(new EvalToolStats.ToolStat("read_memory", toolTotal, toolOk, toolFail, toolUndet, sr, 100L, 50.0, 2)),
            promptTokens,
            promptTokens == null ? null : promptTokens / 2,
            promptTokens == null ? null : 0.5,
            completionTokens,
            promptTokens == null ? null : 0L,
            cost,
            "USD",
            "resp",
            cPass,
            cFail,
            cNotRun,
            cTotal,
            cTotal == 0 ? null : (double) cPass / cTotal,
            List.of(),
            List.of(),
            List.of(),
            batchId + "/" + caseId + "/attempt-" + attemptNo + ".json");
    }

    private static EvalReport.AttemptReport errorAttempt(
        String batchId, String caseId, String caseVersion, int attemptNo, String cat, String summary) {
        return new EvalReport.AttemptReport(
            batchId,
            null,
            caseId,
            caseVersion,
            "memory",
            attemptNo,
            null,
            List.of(),
            "ERROR",
            EvalReport.Verdict.ERROR,
            cat,
            summary,
            "deepseek-chat",
            "https://api.example.com",
            "sha",
            "p",
            "t",
            50L,
            null,
            null,
            null,
            null,
            0,
            0,
            0,
            0,
            null,
            List.of(),
            null,
            null,
            null,
            null,
            null,
            null,
            "USD",
            "",
            0,
            0,
            0,
            0,
            null,
            List.of(),
            List.of(),
            List.of(summary),
            batchId + "/" + caseId + "/attempt-" + attemptNo + ".json");
    }
}
