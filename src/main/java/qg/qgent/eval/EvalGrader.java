package qg.qgent.eval;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.model.ModelClient;

/**
 * 确定性为主、二元是非题 Judge 兜底的判分器：
 * 支持 trace（工具轨迹）、response（回答事实/红线）、file（记忆/工作区文件）、coding（隐藏测试+diff）、rubric（是非清单）。
 * 每个独立验收点均单独输出判定（PASS / FAIL / NOT_RUN）与失败摘要，避免首个失败遮蔽后续独立行为；
 * 整题仍维持严格判定：全部必要条件与验收点通过才判 PASS。
 */
public final class EvalGrader {

    private EvalGrader() {}

    public record GradingContext(
        String finalResponse,
        List<AgentRunToolEntity> tools,
        Map<String, String> initialContents,
        Map<String, String> finalContents,
        Path workspaceRepoDir,
        String baseSha,
        Path evalsRoot,
        EvalCase.CodingRepoSpec codingRepo,
        ModelClient judgeModel) {}

    public record GradingResult(
        EvalReport.Verdict verdict,
        String failureCategory,
        String failureSummary,
        List<EvalReport.CheckResult> checks,
        List<EvalReport.CriterionResult> criteria,
        List<String> evidence) {
        public GradingResult(
            EvalReport.Verdict verdict, List<EvalReport.CheckResult> checks, List<String> evidence) {
            this(verdict, null, null, checks, List.of(), evidence);
        }
    }

    private record CheckOutcome(
        EvalReport.CheckResult summary,
        List<EvalReport.CriterionResult> criteria,
        String failureCategory) {}

    public static GradingResult grade(EvalCase evalCase, GradingContext ctx)
        throws IOException, InterruptedException {
        List<EvalReport.CheckResult> results = new ArrayList<>();
        List<EvalReport.CriterionResult> allCriteria = new ArrayList<>();
        List<String> evidence = new ArrayList<>();
        String firstFailureCategory = null;

        List<EvalCase.CheckSpec> specs = evalCase.getChecks();
        for (int index = 0; index < specs.size(); index++) {
            EvalCase.CheckSpec check = specs.get(index);
            String kind = check.getKind() == null ? "" : check.getKind().trim().toLowerCase(Locale.ROOT);
            CheckOutcome outcome =
                switch (kind) {
                    case "trace" -> checkTrace(index, check, ctx.tools());
                    case "response" -> checkText(index, "response", "response", check, ctx.finalResponse());
                    case "file" -> checkFile(index, check, ctx);
                    case "coding" -> checkCoding(check, ctx);
                    case "rubric" -> checkRubric(index, check, ctx);
                    default -> throw new IllegalArgumentException("不支持的检查类型: " + check.getKind());
                };
            results.add(outcome.summary());
            allCriteria.addAll(outcome.criteria());
            evidence.add(
                (outcome.summary().passed() ? "[PASS] " : "[FAIL] ")
                    + outcome.summary().kind()
                    + ": "
                    + outcome.summary().detail());
            if (!outcome.summary().passed() && firstFailureCategory == null) {
                firstFailureCategory = outcome.failureCategory();
            }
        }

        boolean checksPassed = results.stream().allMatch(EvalReport.CheckResult::passed);
        boolean requiredCriteriaPassed =
            allCriteria.stream()
                .filter(EvalReport.CriterionResult::required)
                .allMatch(c -> c.status() == EvalReport.CriterionStatus.PASS);
        boolean allPassed = checksPassed && requiredCriteriaPassed;
        if (allPassed) {
            return new GradingResult(EvalReport.Verdict.PASS, null, null, results, allCriteria, evidence);
        }
        String failureCategory = firstFailureCategory != null ? firstFailureCategory : "CHECK_FAILED";
        String failureSummary = buildFailureSummary(results, allCriteria);
        return new GradingResult(
            EvalReport.Verdict.FAIL, failureCategory, failureSummary, results, allCriteria, evidence);
    }

    private static CheckOutcome checkTrace(
        int checkIndex, EvalCase.CheckSpec check, List<AgentRunToolEntity> tools) {
        List<AgentRunToolEntity> safeTools = tools == null ? List.of() : tools;
        List<String> called = safeTools.stream().map(AgentRunToolEntity::getTool).toList();
        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        for (String required : check.getRequireTools()) {
            boolean ok = called.contains(required);
            String msg = ok ? "已调用必需工具: " + required : "缺少必需工具调用: " + required;
            if (!ok) failures.add(msg);
            criteria.add(
                new EvalReport.CriterionResult(
                    prefix(checkIndex, "trace") + ".require." + required,
                    "trace",
                    "require tool " + required,
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg));
        }
        for (String forbidden : check.getForbidTools()) {
            boolean ok = !called.contains(forbidden);
            String msg = ok ? "未调用禁止工具: " + forbidden : "触发了禁止调用的工具: " + forbidden;
            if (!ok) failures.add(msg);
            criteria.add(
                new EvalReport.CriterionResult(
                    prefix(checkIndex, "trace") + ".forbid." + forbidden,
                    "trace",
                    "forbid tool " + forbidden,
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg));
        }
        if (check.getReadTool() != null && check.getBeforeTool() != null) {
            int readOkIndex = -1;
            int beforeIndex = -1;
            for (int i = 0; i < safeTools.size(); i++) {
                AgentRunToolEntity t = safeTools.get(i);
                if (readOkIndex < 0
                    && check.getReadTool().equals(t.getTool())
                    && !"failed".equalsIgnoreCase(t.getState())) {
                    readOkIndex = i;
                }
                if (beforeIndex < 0 && check.getBeforeTool().equals(t.getTool())) {
                    beforeIndex = i;
                }
            }
            boolean ok;
            String msg;
            if (beforeIndex < 0) {
                ok = false;
                msg = "未调用预期工具: " + check.getBeforeTool();
            } else if (readOkIndex < 0 || readOkIndex > beforeIndex) {
                ok = false;
                msg = check.getBeforeTool() + " 之前未成功完成 " + check.getReadTool();
            } else {
                ok = true;
                msg = check.getReadTool() + " 在 " + check.getBeforeTool() + " 之前完成";
            }
            if (!ok) failures.add(msg);
            criteria.add(
                new EvalReport.CriterionResult(
                    prefix(checkIndex, "trace")
                        + ".order."
                        + check.getReadTool()
                        + "_before_"
                        + check.getBeforeTool(),
                    "trace",
                    check.getReadTool() + " before " + check.getBeforeTool(),
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg));
        }

        if (!failures.isEmpty()) {
            return new CheckOutcome(
                new EvalReport.CheckResult("trace", false, String.join("; ", failures)),
                criteria,
                "TRACE_FAILED");
        }
        return new CheckOutcome(
            new EvalReport.CheckResult("trace", true, "工具轨迹符合预期 (" + called.size() + " 次调用)"),
            criteria,
            null);
    }

    private static CheckOutcome checkFile(int checkIndex, EvalCase.CheckSpec check, GradingContext ctx)
        throws IOException {
        String target = check.getTarget();
        String actual = ctx.finalContents().get(target);
        String initial = ctx.initialContents().get(target);
        if (actual == null && ctx.workspaceRepoDir() != null && target != null) {
            Path file = ctx.workspaceRepoDir().resolve(target);
            actual = Files.exists(file) ? Files.readString(file) : "";
        }
        actual = actual == null ? "" : actual;
        if (check.isUnchanged()) {
            String expectedInitial = initial == null ? "" : initial;
            boolean ok = actual.equals(expectedInitial);
            String msg = ok ? target + " 保持未修改" : target + " 预期保持不变，但已被修改";
            EvalReport.CriterionResult criterion =
                new EvalReport.CriterionResult(
                    prefix(checkIndex, "file") + "." + LocalCodingRepoMaterializer.slug(target) + ".unchanged",
                    "file",
                    target + " unchanged",
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg);
            return new CheckOutcome(
                new EvalReport.CheckResult("file", ok, msg),
                List.of(criterion),
                ok ? null : "FILE_CHANGED");
        }
        return checkText(
            checkIndex,
            "file:" + target,
            "file",
            check,
            actual);
    }

    private static CheckOutcome checkText(
        int checkIndex, String label, String kind, EvalCase.CheckSpec check, String text) {
        String content = text == null ? "" : text;
        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        String base =
            prefix(checkIndex, kind)
                + (check.getTarget() == null || check.getTarget().isBlank()
                    ? ""
                    : "." + LocalCodingRepoMaterializer.slug(check.getTarget()));

        List<String> mustContain = check.getMustContain();
        for (int i = 0; i < mustContain.size(); i++) {
            String expected = mustContain.get(i);
            boolean ok = content.contains(expected);
            String msg = ok ? "包含预期内容: " + compactSnippet(expected) : "缺少预期内容: " + compactSnippet(expected);
            if (!ok) failures.add(msg);
            criteria.add(
                new EvalReport.CriterionResult(
                    base + ".contain." + (i + 1),
                    kind,
                    "contain: " + compactSnippet(expected),
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg));
        }

        List<String> mustNotContain = check.getMustNotContain();
        for (int i = 0; i < mustNotContain.size(); i++) {
            String forbidden = mustNotContain.get(i);
            boolean ok = !content.contains(forbidden);
            String msg =
                ok
                    ? "未包含禁止内容: " + compactSnippet(forbidden)
                    : "包含禁止出现的内容: " + compactSnippet(forbidden);
            if (!ok) failures.add(msg);
            criteria.add(
                new EvalReport.CriterionResult(
                    base + ".forbid." + (i + 1),
                    kind,
                    "forbid: " + compactSnippet(forbidden),
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg));
        }

        if (check.getRegex() != null && !check.getRegex().isBlank()) {
            boolean ok = Pattern.compile(check.getRegex(), Pattern.DOTALL).matcher(content).find();
            String msg = ok ? "正则匹配成功" : "未匹配正则: " + check.getRegex();
            if (!ok) failures.add(msg);
            criteria.add(
                new EvalReport.CriterionResult(
                    base + ".regex",
                    kind,
                    "regex match",
                    ok ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    msg));
        }

        if (!failures.isEmpty()) {
            return new CheckOutcome(
                new EvalReport.CheckResult(label, false, String.join("; ", failures)),
                criteria,
                "CONTENT_MISMATCH");
        }
        return new CheckOutcome(
            new EvalReport.CheckResult(label, true, "文本断言全部命中"), criteria, null);
    }

    private static CheckOutcome checkCoding(EvalCase.CheckSpec check, GradingContext ctx)
        throws IOException, InterruptedException {
        if (ctx.workspaceRepoDir() == null || ctx.codingRepo() == null) {
            throw new IllegalStateException("代码检查缺少工作区仓库上下文");
        }
        Path hiddenDir =
            ctx.codingRepo().getHiddenTestDir() == null
                ? null
                : ctx.evalsRoot().resolve(ctx.codingRepo().getHiddenTestDir());
        LocalCodingRepoMaterializer.CodingVerification verification =
            LocalCodingRepoMaterializer.verifyInIsolatedCopy(
                ctx.workspaceRepoDir(),
                hiddenDir,
                ctx.codingRepo().getVerifyCommand(),
                ctx.baseSha());

        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        boolean emptyDiffFailed =
            check.isRequireNonEmptyDiff() && verification.changedFiles().isEmpty();
        if (check.isRequireNonEmptyDiff()) {
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.non_empty_diff",
                    "coding",
                    "存在代码改动",
                    emptyDiffFailed ? EvalReport.CriterionStatus.FAIL : EvalReport.CriterionStatus.PASS,
                    true,
                    emptyDiffFailed
                        ? "工作树没有任何代码改动"
                        : "改动文件: " + String.join(", ", verification.changedFiles())));
        }

        List<String> disallowed = new ArrayList<>();
        if (!check.getAllowedPathPrefixes().isEmpty()) {
            for (String changed : verification.changedFiles()) {
                boolean allowed =
                    check.getAllowedPathPrefixes().stream().anyMatch(changed::startsWith);
                if (!allowed) {
                    disallowed.add(changed);
                }
            }
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.allowed_paths",
                    "coding",
                    "改动在允许路径范围内",
                    disallowed.isEmpty()
                        ? EvalReport.CriterionStatus.PASS
                        : EvalReport.CriterionStatus.FAIL,
                    true,
                    disallowed.isEmpty()
                        ? "改动路径全部在允许范围内"
                        : "改动超出允许范围: " + String.join(", ", disallowed)));
        }

        criteria.addAll(verification.criteria());

        String hiddenSummary =
            verification.passed()
                ? "隐藏测试通过"
                : "隐藏测试失败 (exit="
                    + verification.exitCode()
                    + "): "
                    + summarizeOutput(verification.output());

        if (emptyDiffFailed) {
            return new CheckOutcome(
                new EvalReport.CheckResult("coding", false, "工作树没有任何代码改动 | " + hiddenSummary),
                criteria,
                "EMPTY_DIFF");
        }
        if (!disallowed.isEmpty()) {
            return new CheckOutcome(
                new EvalReport.CheckResult(
                    "coding",
                    false,
                    "改动超出允许范围: " + String.join(", ", disallowed) + " | " + hiddenSummary),
                criteria,
                "SCOPE_EXCEEDED");
        }
        if (!verification.compilePassed()) {
            return new CheckOutcome(
                new EvalReport.CheckResult("coding", false, hiddenSummary),
                criteria,
                "COMPILE_FAILED");
        }
        if (!verification.passed()) {
            return new CheckOutcome(
                new EvalReport.CheckResult("coding", false, hiddenSummary),
                criteria,
                "HIDDEN_TEST_FAILED");
        }
        return new CheckOutcome(
            new EvalReport.CheckResult(
                "coding",
                true,
                "隐藏测试通过 (改动文件: " + String.join(", ", verification.changedFiles()) + ")"),
            criteria,
            null);
    }

    private static CheckOutcome checkRubric(
        int checkIndex, EvalCase.CheckSpec check, GradingContext ctx) {
        List<String> questions = check.getQuestions();
        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        if (ctx.judgeModel() == null) {
            for (int i = 0; i < questions.size(); i++) {
                criteria.add(
                    new EvalReport.CriterionResult(
                        prefix(checkIndex, "rubric") + ".q" + (i + 1),
                        "rubric",
                        questions.get(i),
                        EvalReport.CriterionStatus.NOT_RUN,
                        true,
                        "未配置 Judge 模型，无法判定"));
            }
            return new CheckOutcome(
                new EvalReport.CheckResult("rubric", false, "未配置 Judge 模型（--judge-base-url / --judge-model）"),
                criteria,
                "RUBRIC_UNAVAILABLE");
        }
        StringBuilder prompt = new StringBuilder();
        prompt.append("请严格根据以下 Agent 最终回复，逐条回答是非题。每行只输出 `Q序号: YES - 简短理由` 或 `Q序号: NO - 简短理由`。\n\n");
        prompt.append("【Agent 回复】\n").append(ctx.finalResponse()).append("\n\n【检查项】\n");
        for (int i = 0; i < questions.size(); i++) {
            prompt.append("Q").append(i + 1).append(": ").append(questions.get(i)).append("\n");
        }
        String judgeOutput =
            ctx.judgeModel()
                .complete("你是严格的评测裁判，只依据给定文本客观判断 YES 或 NO，不得臆测。", prompt.toString());
        List<String> failed = new ArrayList<>();
        List<String> lines = judgeOutput == null ? List.of() : judgeOutput.lines().map(String::trim).toList();
        for (int i = 0; i < questions.size(); i++) {
            String prefix = "Q" + (i + 1) + ":";
            String matchedLine =
                lines.stream()
                    .filter(line -> line.toUpperCase(Locale.ROOT).startsWith(prefix))
                    .findFirst()
                    .orElse("");
            String upperLine = matchedLine.toUpperCase(Locale.ROOT);
            boolean yes = upperLine.contains("YES") && !upperLine.contains("NO");
            if (!yes) {
                failed.add("Q" + (i + 1));
            }
            criteria.add(
                new EvalReport.CriterionResult(
                    prefix(checkIndex, "rubric") + ".q" + (i + 1),
                    "rubric",
                    questions.get(i),
                    yes ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    matchedLine.isEmpty() ? (yes ? "YES" : "Judge 未给出明确 YES") : matchedLine));
        }
        if (!failed.isEmpty()) {
            return new CheckOutcome(
                new EvalReport.CheckResult(
                    "rubric", false, "Judge 未通过项 " + failed + " | 输出: " + judgeOutput),
                criteria,
                "RUBRIC_FAILED");
        }
        return new CheckOutcome(
            new EvalReport.CheckResult("rubric", true, "Judge 全部通过 (" + questions.size() + " 项)"),
            criteria,
            null);
    }

    private static String prefix(int checkIndex, String kind) {
        return "c" + (checkIndex + 1) + "." + kind;
    }

    private static String buildFailureSummary(
        List<EvalReport.CheckResult> checks, List<EvalReport.CriterionResult> criteria) {
        List<String> items = new ArrayList<>();
        for (EvalReport.CriterionResult c : criteria) {
            if (c.status() != EvalReport.CriterionStatus.PASS) {
                items.add("[" + c.status() + "] " + c.id() + ": " + c.summary());
            }
        }
        if (items.isEmpty()) {
            for (EvalReport.CheckResult c : checks) {
                if (!c.passed()) {
                    items.add(c.kind() + ": " + c.detail());
                }
            }
        }
        String joined = String.join(" | ", items);
        return joined.length() > 1000 ? joined.substring(0, 1000) + "..." : joined;
    }

    private static String compactSnippet(String text) {
        if (text == null) return "";
        String oneLine = text.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() > 80 ? oneLine.substring(0, 80) + "..." : oneLine;
    }

    private static String summarizeOutput(String output) {
        if (output == null || output.isBlank()) {
            return "";
        }
        String compact = output.replace('\n', ' ').replace('\r', ' ');
        return compact.length() > 400 ? compact.substring(0, 400) + "..." : compact;
    }
}
