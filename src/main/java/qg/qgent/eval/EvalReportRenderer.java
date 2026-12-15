package qg.qgent.eval;

import qg.qgent.eval.EvalReport.*;
import java.util.Locale;

/** 将批次汇总与可比基线渲染为 Markdown。 */
public final class EvalReportRenderer {
    private EvalReportRenderer() {}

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
        } else if (legacyBaseline != null && suite.passRate() != null && legacyBaseline.passRate() != null) {
            deltaSuffix = String.format(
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
        appendMetricRow(sb, "Avg Tool Calls", cmp.avgToolCalls(), "%.2f", "%+.2f");
        appendMetricRow(sb, "Avg Wall Clock (ms)", cmp.avgWallClockMs(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg TTFT (ms)", cmp.avgTtftMs(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Tool Success Rate (%)", cmp.toolSuccessRatePp(), "%.1f%%", "%+.1f pp");
        appendMetricRow(sb, "Avg Prompt Tokens", cmp.avgPromptTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Completion Tokens", cmp.avgCompletionTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Reasoning Tokens", cmp.avgReasoningTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Cached Tokens", cmp.avgCachedTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Cache Hit Rate (%)", cmp.cacheHitRatePp(), "%.1f%%", "%+.1f pp");
        appendMetricRow(sb, "Avg Total Tokens", cmp.avgTotalTokens(), "%.0f", "%+.0f");
        appendMetricRow(sb, "Avg Cost", cmp.avgCost(), "%.4f", "%+.4f");
        sb.append("\n");

        if (cmp.toolDiffs() != null && !cmp.toolDiffs().isEmpty()) {
            sb.append("### Tool Usage Diffs\n\n");
            sb.append("| Tool | Baseline Calls | Current Calls | Baseline SR | Current SR | SR Delta |\n");
            sb.append("| :--- | :---: | :---: | :---: | :---: | :---: |\n");
            for (EvalComparison.ToolDelta t : cmp.toolDiffs()) {
                sb.append(
                    String.format(
                        Locale.ROOT,
                        "| `%s` | %d | %d | %s | %s | %s |\n",
                        t.tool(),
                        t.baselineTotal(),
                        t.currentTotal(),
                        fmtPct(t.baselineSuccessRate()),
                        fmtPct(t.currentSuccessRate()),
                        t.successRateDeltaPp() == null
                            ? "N/A"
                            : String.format(Locale.ROOT, "%+.1f pp", t.successRateDeltaPp())));
            }
            sb.append("\n");
        }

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
