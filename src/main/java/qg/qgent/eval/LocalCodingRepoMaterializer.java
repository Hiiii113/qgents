package qg.qgent.eval;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 轻量本地代码题库工具：
 * 1. 从 evals/fixtures/ 下的纯源码快照在工作区初始化干净的本地 Git 仓库与固定基线提交；
 * 2. 运行结束后把工作区复制到独立验收目录，注入隐藏测试并执行验收命令，不污染原工作树，
 *    同时解析每个独立验收点（PASS / FAIL / NOT_RUN）。
 */
public final class LocalCodingRepoMaterializer {
    private static final String CRITERION_PREFIX = "EVAL_CRITERION|";
    private static final Pattern JAVA_SCENARIO_PATTERN =
        Pattern.compile("\\bscenario\\(\\s*\"([^\"]+)\"");
    private static final Pattern NODE_TEST_PATTERN =
        Pattern.compile("\\btest\\(\\s*\"([^\"]+)\"");
    private static final Pattern TAP_RESULT_PATTERN =
        Pattern.compile("^(ok|not ok)\\s+\\d+\\s+-\\s+(.*)$");

    private LocalCodingRepoMaterializer() {}

    public static String materializeRepo(Path fixtureDir, Path targetRepoDir)
        throws IOException, InterruptedException {
        if (!Files.isDirectory(fixtureDir)) {
            throw new IllegalArgumentException("代码题库模板目录不存在: " + fixtureDir);
        }
        deleteRecursively(targetRepoDir);
        copyDirectory(fixtureDir, targetRepoDir, false);
        runCommand(targetRepoDir, List.of("git", "init"), 30, true);
        runCommand(targetRepoDir, List.of("git", "config", "core.autocrlf", "false"), 15, true);
        runCommand(targetRepoDir, List.of("git", "config", "user.name", "qgents-eval"), 15, true);
        runCommand(targetRepoDir, List.of("git", "config", "user.email", "eval@qgents.local"), 15, true);
        runCommand(targetRepoDir, List.of("git", "add", "."), 30, true);
        runCommand(targetRepoDir, List.of("git", "commit", "-m", "eval: base commit"), 30, true);
        CommandResult rev = runCommand(targetRepoDir, List.of("git", "rev-parse", "HEAD"), 15, false);
        return rev.output().trim();
    }

    public static CodingVerification verifyInIsolatedCopy(
        Path agentRepoDir, Path hiddenTestDir, String verifyCommand, String baseSha)
        throws IOException, InterruptedException {
        List<String> changedFiles = changedFiles(agentRepoDir, baseSha);
        Path verifyDir = Files.createTempDirectory("qgents-eval-verify-");
        try {
            copyDirectory(agentRepoDir, verifyDir, true);
            if (hiddenTestDir != null && Files.isDirectory(hiddenTestDir)) {
                copyDirectory(hiddenTestDir, verifyDir, false);
            }
            return executeVerification(verifyDir, hiddenTestDir, verifyCommand, changedFiles);
        } finally {
            deleteRecursively(verifyDir);
        }
    }

    private static CodingVerification executeVerification(
        Path verifyDir, Path hiddenTestDir, String verifyCommand, List<String> changedFiles)
        throws IOException, InterruptedException {
        String trimmed = verifyCommand == null ? "" : verifyCommand.trim();
        if (trimmed.startsWith("node --test ")) {
            return verifyNodeTests(verifyDir, hiddenTestDir, trimmed, changedFiles);
        }
        List<String> segments = splitAndSegments(trimmed);
        if (segments.size() >= 2 && segments.get(0).startsWith("javac ")) {
            return verifyJavaCommands(verifyDir, hiddenTestDir, segments, changedFiles);
        }
        return verifyGenericCommand(verifyDir, hiddenTestDir, trimmed, changedFiles);
    }

    private static CodingVerification verifyJavaCommands(
        Path verifyDir, Path hiddenTestDir, List<String> segments, List<String> changedFiles)
        throws IOException, InterruptedException {
        List<String> expectedHidden = discoverJavaScenarios(hiddenTestDir);
        String compileCmd = segments.get(0);
        CommandResult compile = runShell(verifyDir, compileCmd, 120);
        if (compile.exitCode() != 0) {
            List<EvalReport.CriterionResult> criteria = new ArrayList<>();
            String reason = "编译失败: " + compact(compile.output());
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.compile",
                    "coding",
                    "代码编译",
                    EvalReport.CriterionStatus.FAIL,
                    true,
                    reason));
            if (segments.size() >= 3) {
                criteria.add(
                    new EvalReport.CriterionResult(
                        "coding.smoke",
                        "coding",
                        "冒烟测试",
                        EvalReport.CriterionStatus.NOT_RUN,
                        true,
                        "编译失败，无法执行"));
            }
            for (String scenarioId : expectedHidden) {
                criteria.add(
                    new EvalReport.CriterionResult(
                        "coding.hidden." + scenarioId,
                        "coding",
                        scenarioId,
                        EvalReport.CriterionStatus.NOT_RUN,
                        true,
                        "编译失败，无法执行"));
            }
            return new CodingVerification(
                false, compile.exitCode(), compile.output(), changedFiles, false, false, criteria);
        }

        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        StringBuilder combinedOutput = new StringBuilder();
        if (!compile.output().isBlank()) {
            combinedOutput.append(compile.output()).append('\n');
        }
        boolean smokePassed = true;
        int exitCode = 0;

        List<String> runCommands = segments.subList(1, segments.size());
        String smokeCmd = runCommands.size() >= 2 ? runCommands.get(0) : null;
        List<String> hiddenCmds =
            smokeCmd == null ? runCommands : runCommands.subList(1, runCommands.size());

        if (smokeCmd != null) {
            CommandResult smoke = runShell(verifyDir, smokeCmd, 120);
            smokePassed = smoke.exitCode() == 0;
            if (!smokePassed) {
                exitCode = smoke.exitCode();
            }
            if (!smoke.output().isBlank()) {
                combinedOutput.append(smoke.output()).append('\n');
            }
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.smoke",
                    "coding",
                    "冒烟测试",
                    smokePassed ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    smokePassed ? "冒烟测试通过" : "冒烟测试失败: " + compact(smoke.output())));
        }

        Map<String, EvalReport.CriterionResult> observedHidden = new LinkedHashMap<>();
        boolean hiddenAllOk = true;
        for (String hiddenCmd : hiddenCmds) {
            CommandResult hidden = runShell(verifyDir, hiddenCmd, 120);
            if (!hidden.output().isBlank()) {
                combinedOutput.append(hidden.output()).append('\n');
            }
            if (hidden.exitCode() != 0) {
                hiddenAllOk = false;
                if (exitCode == 0) {
                    exitCode = hidden.exitCode();
                }
            }
            for (EvalReport.CriterionResult parsed : parseJavaCriteria(hidden.output())) {
                observedHidden.put(parsed.id(), parsed);
            }
        }

        for (String scenarioId : expectedHidden) {
            String fullId = "coding.hidden." + scenarioId;
            EvalReport.CriterionResult found = observedHidden.remove(fullId);
            if (found != null) {
                criteria.add(found);
            } else {
                hiddenAllOk = false;
                criteria.add(
                    new EvalReport.CriterionResult(
                        fullId,
                        "coding",
                        scenarioId,
                        EvalReport.CriterionStatus.NOT_RUN,
                        true,
                        "未执行完成，可能提前中止或超时"));
            }
        }
        criteria.addAll(observedHidden.values());

        if (criteria.stream().noneMatch(c -> c.id().startsWith("coding.hidden."))) {
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.hidden.verify",
                    "coding",
                    "隐藏测试",
                    hiddenAllOk ? EvalReport.CriterionStatus.PASS : EvalReport.CriterionStatus.FAIL,
                    true,
                    hiddenAllOk ? "隐藏测试通过" : "隐藏测试失败: " + compact(combinedOutput.toString())));
        } else if (!hiddenAllOk
            && criteria.stream()
                .filter(c -> c.id().startsWith("coding.hidden."))
                .allMatch(c -> c.status() == EvalReport.CriterionStatus.PASS)) {
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.hidden.exit",
                    "coding",
                    "隐藏测试退出码",
                    EvalReport.CriterionStatus.FAIL,
                    true,
                    "隐藏测试非零退出 (exit=" + exitCode + "): " + compact(combinedOutput.toString())));
        }

        boolean passed =
            smokePassed
                && hiddenAllOk
                && exitCode == 0
                && criteria.stream()
                    .filter(EvalReport.CriterionResult::required)
                    .allMatch(c -> c.status() == EvalReport.CriterionStatus.PASS);
        return new CodingVerification(
            passed, exitCode, combinedOutput.toString(), changedFiles, true, smokePassed, criteria);
    }

    private static CodingVerification verifyNodeTests(
        Path verifyDir, Path hiddenTestDir, String verifyCommand, List<String> changedFiles)
        throws IOException, InterruptedException {
        List<String> smokeTests = discoverNodeTests(verifyDir.resolve("test/smoke.test.mjs"));
        List<String> hiddenTests = discoverNodeTestsInDir(hiddenTestDir);
        Set<String> smokeSet = new LinkedHashSet<>(smokeTests);

        String tapCommand =
            verifyCommand.contains("--test-reporter")
                ? verifyCommand
                : verifyCommand.replaceFirst("^node\\s+--test\\s+", "node --test --test-reporter=tap ");
        CommandResult result = runShell(verifyDir, tapCommand, 120);

        List<TapCase> parsed = parseTap(result.output());
        Map<String, TapCase> byTitle = new LinkedHashMap<>();
        List<TapCase> loadFailures = new ArrayList<>();
        for (TapCase tap : parsed) {
            if (tap.title().endsWith(".mjs") || tap.title().endsWith(".js")) {
                if (!tap.passed()) {
                    loadFailures.add(tap);
                }
            } else {
                byTitle.put(tap.title(), tap);
            }
        }

        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        boolean compilePassed = loadFailures.isEmpty();
        if (!loadFailures.isEmpty()) {
            String summary =
                loadFailures.stream()
                    .map(f -> f.title() + ": " + f.detail())
                    .reduce((a, b) -> a + "; " + b)
                    .orElse("测试文件加载失败");
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.compile",
                    "coding",
                    "模块加载",
                    EvalReport.CriterionStatus.FAIL,
                    true,
                    compact(summary)));
        }

        boolean smokePassed = true;
        for (String title : smokeTests) {
            TapCase tap = byTitle.remove(title);
            String id = "coding.smoke." + slug(title);
            if (tap == null) {
                smokePassed = false;
                criteria.add(
                    new EvalReport.CriterionResult(
                        id,
                        "coding",
                        title,
                        EvalReport.CriterionStatus.NOT_RUN,
                        true,
                        loadFailures.isEmpty() ? "未执行完成" : "模块加载失败，无法执行"));
            } else {
                if (!tap.passed()) smokePassed = false;
                criteria.add(
                    new EvalReport.CriterionResult(
                        id,
                        "coding",
                        title,
                        tap.passed()
                            ? EvalReport.CriterionStatus.PASS
                            : EvalReport.CriterionStatus.FAIL,
                        true,
                        tap.passed() ? "通过" : compact(tap.detail())));
            }
        }

        for (String title : hiddenTests) {
            TapCase tap = byTitle.remove(title);
            String id = "coding.hidden." + slug(title);
            if (tap == null) {
                criteria.add(
                    new EvalReport.CriterionResult(
                        id,
                        "coding",
                        title,
                        EvalReport.CriterionStatus.NOT_RUN,
                        true,
                        loadFailures.isEmpty() ? "未执行完成" : "模块加载失败，无法执行"));
            } else {
                criteria.add(
                    new EvalReport.CriterionResult(
                        id,
                        "coding",
                        title,
                        tap.passed()
                            ? EvalReport.CriterionStatus.PASS
                            : EvalReport.CriterionStatus.FAIL,
                        true,
                        tap.passed() ? "通过" : compact(tap.detail())));
            }
        }

        for (TapCase remaining : byTitle.values()) {
            String prefix = smokeSet.contains(remaining.title()) ? "coding.smoke." : "coding.hidden.";
            criteria.add(
                new EvalReport.CriterionResult(
                    prefix + slug(remaining.title()),
                    "coding",
                    remaining.title(),
                    remaining.passed()
                        ? EvalReport.CriterionStatus.PASS
                        : EvalReport.CriterionStatus.FAIL,
                    true,
                    remaining.passed() ? "通过" : compact(remaining.detail())));
        }

        if (criteria.isEmpty()) {
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.verify",
                    "coding",
                    "验收命令",
                    result.exitCode() == 0
                        ? EvalReport.CriterionStatus.PASS
                        : EvalReport.CriterionStatus.FAIL,
                    true,
                    result.exitCode() == 0 ? "验收通过" : compact(result.output())));
        }

        boolean passed =
            result.exitCode() == 0
                && compilePassed
                && criteria.stream()
                    .filter(EvalReport.CriterionResult::required)
                    .allMatch(c -> c.status() == EvalReport.CriterionStatus.PASS);
        return new CodingVerification(
            passed, result.exitCode(), result.output(), changedFiles, compilePassed, smokePassed, criteria);
    }

    private static CodingVerification verifyGenericCommand(
        Path verifyDir, Path hiddenTestDir, String verifyCommand, List<String> changedFiles)
        throws IOException, InterruptedException {
        CommandResult result = runShell(verifyDir, verifyCommand, 120);
        List<EvalReport.CriterionResult> parsed = parseJavaCriteria(result.output());
        List<EvalReport.CriterionResult> criteria = new ArrayList<>();
        if (!parsed.isEmpty()) {
            criteria.addAll(parsed);
        } else {
            criteria.add(
                new EvalReport.CriterionResult(
                    "coding.verify",
                    "coding",
                    "验收命令",
                    result.exitCode() == 0
                        ? EvalReport.CriterionStatus.PASS
                        : EvalReport.CriterionStatus.FAIL,
                    true,
                    result.exitCode() == 0 ? "隐藏测试通过" : compact(result.output())));
        }
        boolean passed =
            result.exitCode() == 0
                && criteria.stream()
                    .filter(EvalReport.CriterionResult::required)
                    .allMatch(c -> c.status() == EvalReport.CriterionStatus.PASS);
        return new CodingVerification(
            passed, result.exitCode(), result.output(), changedFiles, true, null, criteria);
    }

    static List<EvalReport.CriterionResult> parseJavaCriteria(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<EvalReport.CriterionResult> list = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith(CRITERION_PREFIX)) {
                continue;
            }
            String rest = trimmed.substring(CRITERION_PREFIX.length());
            String[] parts = rest.split("\\|", 3);
            if (parts.length < 2) {
                continue;
            }
            String statusRaw = parts[0].trim().toUpperCase(Locale.ROOT);
            String id = parts[1].trim();
            String summary = parts.length >= 3 ? parts[2].trim() : "";
            EvalReport.CriterionStatus status =
                switch (statusRaw) {
                    case "PASS" -> EvalReport.CriterionStatus.PASS;
                    case "NOT_RUN" -> EvalReport.CriterionStatus.NOT_RUN;
                    default -> EvalReport.CriterionStatus.FAIL;
                };
            list.add(
                new EvalReport.CriterionResult(
                    "coding.hidden." + id,
                    "coding",
                    id,
                    status,
                    true,
                    summary.isEmpty() ? (status == EvalReport.CriterionStatus.PASS ? "通过" : "失败") : summary));
        }
        return list;
    }

    static List<String> discoverJavaScenarios(Path hiddenTestDir) throws IOException {
        if (hiddenTestDir == null || !Files.isDirectory(hiddenTestDir)) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(hiddenTestDir)) {
            List<Path> javaFiles =
                walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path file : javaFiles) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                Matcher matcher = JAVA_SCENARIO_PATTERN.matcher(content);
                while (matcher.find()) {
                    String id = matcher.group(1).trim();
                    if (!id.isEmpty() && !ids.contains(id)) {
                        ids.add(id);
                    }
                }
            }
        }
        return ids;
    }

    static List<String> discoverNodeTestsInDir(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        List<String> titles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> testFiles =
                walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".test.mjs"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path file : testFiles) {
                for (String title : discoverNodeTests(file)) {
                    if (!titles.contains(title)) {
                        titles.add(title);
                    }
                }
            }
        }
        return titles;
    }

    private static List<String> discoverNodeTests(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }
        List<String> titles = new ArrayList<>();
        String content = Files.readString(file, StandardCharsets.UTF_8);
        Matcher matcher = NODE_TEST_PATTERN.matcher(content);
        while (matcher.find()) {
            String title = matcher.group(1).trim();
            if (!title.isEmpty() && !titles.contains(title)) {
                titles.add(title);
            }
        }
        return titles;
    }

    private record TapCase(String title, boolean passed, String detail) {}

    private static List<TapCase> parseTap(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        String[] lines = output.split("\\R");
        List<TapCase> cases = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            // 只解析顶层测试行，忽略缩进的子测试
            if (line.startsWith(" ") || line.startsWith("\t")) {
                continue;
            }
            Matcher matcher = TAP_RESULT_PATTERN.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            boolean passed = "ok".equals(matcher.group(1));
            String title = matcher.group(2).trim();
            StringBuilder detail = new StringBuilder();
            int j = i + 1;
            if (j < lines.length && lines[j].trim().equals("---")) {
                j++;
                while (j < lines.length && !lines[j].trim().equals("...")) {
                    String diag = lines[j].trim();
                    if (diag.startsWith("error:")
                        || diag.startsWith("message:")
                        || diag.startsWith("failureType:")
                        || diag.startsWith("actual:")
                        || diag.startsWith("expected:")) {
                        if (!detail.isEmpty()) detail.append(" | ");
                        detail.append(diag);
                    }
                    j++;
                }
                i = j;
            }
            cases.add(new TapCase(title, passed, detail.toString()));
        }
        return cases;
    }

    private static List<String> splitAndSegments(String command) {
        if (command == null || command.isBlank()) {
            return List.of();
        }
        String[] raw = command.split("\\s*&&\\s*");
        List<String> segments = new ArrayList<>(raw.length);
        for (String part : raw) {
            String t = part.trim();
            if (!t.isEmpty()) {
                segments.add(t);
            }
        }
        return segments;
    }

    static String slug(String title) {
        String normalized =
            title == null
                ? "unnamed"
                : title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        return normalized.isEmpty() ? "criterion" : normalized;
    }

    private static String compact(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        return cleaned.length() > 300 ? cleaned.substring(0, 300) + "..." : cleaned;
    }

    static List<String> changedFiles(Path repoDir, String baseSha)
        throws IOException, InterruptedException {
        List<String> files = new ArrayList<>();
        if (baseSha != null && !baseSha.isBlank()) {
            CommandResult diff =
                runCommand(repoDir, List.of("git", "diff", "--name-only", baseSha), 15, false);
            for (String line : diff.output().split("\\R")) {
                if (!line.isBlank()) files.add(line.trim().replace('\\', '/'));
            }
        }
        CommandResult untracked =
            runCommand(
                repoDir, List.of("git", "ls-files", "--others", "--exclude-standard"), 15, false);
        for (String line : untracked.output().split("\\R")) {
            String normalized = line.trim().replace('\\', '/');
            if (!normalized.isBlank() && !files.contains(normalized)) {
                files.add(normalized);
            }
        }
        return files;
    }

    private static CommandResult runShell(Path cwd, String command, int timeoutSec)
        throws IOException, InterruptedException {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        List<String> cmd =
            windows
                ? List.of("cmd", "/c", command)
                : List.of("sh", "-c", command);
        return runCommand(cwd, cmd, timeoutSec, true);
    }

    private static CommandResult runCommand(
        Path cwd, List<String> command, int timeoutSec, boolean mergeStderr)
        throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(mergeStderr);
        Process process = pb.start();
        byte[] bytes = process.getInputStream().readAllBytes();
        boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return new CommandResult(-1, "Command timed out after " + timeoutSec + "s");
        }
        return new CommandResult(process.exitValue(), new String(bytes, StandardCharsets.UTF_8));
    }

    private static void copyDirectory(Path source, Path target, boolean skipGit) throws IOException {
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path src : walk.toList()) {
                Path rel = source.relativize(src);
                if (skipGit && !rel.toString().isEmpty() && rel.getName(0).toString().equals(".git")) {
                    continue;
                }
                Path dest = target.resolve(rel);
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a))
                .forEach(
                    p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                        }
                    });
        }
    }

    public record CommandResult(int exitCode, String output) {}

    public record CodingVerification(
        boolean passed,
        int exitCode,
        String output,
        List<String> changedFiles,
        boolean compilePassed,
        Boolean smokePassed,
        List<EvalReport.CriterionResult> criteria) {
        public CodingVerification(
            boolean passed, int exitCode, String output, List<String> changedFiles) {
            this(passed, exitCode, output, changedFiles, passed, null, List.of());
        }
    }
}
