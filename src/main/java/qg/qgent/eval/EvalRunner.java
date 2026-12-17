package qg.qgent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.TopicCreateRequest;
import qg.qgent.chat.dto.TopicResponse;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.eval.entity.EvalBatchEntity;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.runtime.AgentChatService;
import qg.qgent.harness.runtime.AgentLoop;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.project.dto.ProjectCreateRequest;
import qg.qgent.project.dto.ProjectResponse;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.team.dto.TeamCreateRequest;
import qg.qgent.team.dto.TeamResponse;
import qg.qgent.team.entity.TeamMemberEntity;
import qg.qgent.team.mapper.TeamMemberMapper;
import qg.qgent.team.service.TeamService;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * 评测主调度器：读取用例 -> 写入题目版本与批次 -> 初始化隔离项目 -> 调用 AgentChatService.runTask ->
 * 按独立验收点判分 -> 落库单行自足尝试结果 -> 自动/指定基线对比 -> 输出 JSON 与 Markdown 报告。
 */
@Service
@RequiredArgsConstructor
public class EvalRunner {
    private static final Logger log = LoggerFactory.getLogger(EvalRunner.class);
    private static final DateTimeFormatter BATCH_TIME =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final Pattern OPENAI_SDK_STATUS =
        Pattern.compile("com\\.openai\\.errors\\.[A-Za-z0-9_]+Exception:\\s*(\\d{3}):");
    private static final Set<Integer> UPSTREAM_HTTP_STATUSES = Set.of(401, 402, 403, 429);

    private final UserMapper userMapper;
    private final TeamService teamService;
    private final TeamMemberMapper teamMemberMapper;
    private final ProjectService projectService;
    private final ProjectMemberMapper projectMemberMapper;
    private final TopicService groupService;
    private final AgentService agentService;
    private final MessageMapper messageMapper;
    private final SkillMapper skillMapper;
    private final ProjectMemoryService projectMemoryService;
    private final TopicMemoryService groupMemoryService;
    private final AgentMemoryService agentMemoryService;
    private final WorkspaceService workspaceService;
    private final ProjectDirectoryService directoryService;
    private final AgentChatService agentChatService;
    private final AgentRunService agentRunService;
    private final AgentRunMapper agentRunMapper;
    private final AgentRunToolMapper agentRunToolMapper;
    private final EvalStore evalStore;
    private final ModelClient modelClient;
    private final ObjectMapper objectMapper;

    public record Options(
        Path evalsDir,
        Path outputRoot,
        String suite,
        String caseId,
        Integer repeatOverride,
        Integer timeoutOverride,
        String profileName,
        Path compareBaseline,
        String baselineBatchId,
        boolean skipAutoBaseline,
        String experimentName,
        String experimentNotes,
        String codeVersion,
        Boolean codeDirty,
        String promptVersion,
        String toolVersion,
        Map<String, Object> configSnapshot,
        ModelClient judgeModel) {
    }

    public EvalReport.SuiteReport run(Options options) throws IOException {
        Path evalsDir = options.evalsDir();
        EvalModelConfig modelConfig =
            EvalModelConfig.load(evalsDir.resolve("models.yaml"), objectMapper);
        List<EvalCase> allCases = EvalCase.loadAll(evalsDir.resolve("cases"), objectMapper);
        List<EvalCase> selected = selectCases(allCases, options.suite(), options.caseId());
        if (selected.isEmpty()) {
            throw new IllegalArgumentException(
                "未匹配到评测用例 (suite=" + options.suite() + ", case=" + options.caseId() + ")");
        }

        Map<String, EvalCaseVersioner.CaseSnapshot> caseSnapshots = new LinkedHashMap<>();
        for (EvalCase evalCase : selected) {
            EvalCaseVersioner.CaseSnapshot snapshot =
                EvalCaseVersioner.snapshot(evalCase, evalsDir, objectMapper);
            caseSnapshots.put(evalCase.getId(), snapshot);
            evalStore.upsertCase(snapshot);
        }

        String modelId = modelClient.modelName() == null ? "unknown" : modelClient.modelName();
        String baseUrl =
            EvalDatabaseGuard.sanitizeUrl(modelClient.baseUrl() == null ? "" : modelClient.baseUrl());
        String currency = modelConfig.currency(modelId, options.profileName());
        String batchId =
            BATCH_TIME.format(Instant.now())
                + "-"
                + sanitize(modelId)
                + "-"
                + UUID.randomUUID().toString().substring(0, 6);
        Path batchDir = options.outputRoot().resolve(batchId);

        GitInfo gitInfo = detectGitInfo();
        String codeVersion =
            isBlank(options.codeVersion()) ? gitInfo.commitSha() : options.codeVersion().trim();
        Boolean codeDirty = options.codeDirty() != null ? options.codeDirty() : gitInfo.dirty();
        String promptVersion =
            isBlank(options.promptVersion()) ? "builtin" : options.promptVersion().trim();
        String toolVersion =
            isBlank(options.toolVersion()) ? "builtin" : options.toolVersion().trim();
        Map<String, Object> safeConfig = sanitizeConfig(options);

        EvalReport.BatchMeta batchMeta =
            new EvalReport.BatchMeta(
                batchId,
                options.experimentName(),
                options.experimentNotes(),
                codeVersion,
                codeDirty,
                promptVersion,
                toolVersion,
                modelId,
                options.profileName(),
                baseUrl,
                currency,
                safeConfig);

        EvalBatchEntity batchEntity = new EvalBatchEntity();
        batchEntity.setBatchId(batchId);
        batchEntity.setExperimentName(options.experimentName());
        batchEntity.setExperimentNotes(options.experimentNotes());
        batchEntity.setStatus("RUNNING");
        batchEntity.setSuiteFilter(options.suite() == null ? "all" : options.suite());
        batchEntity.setCaseFilter(options.caseId());
        batchEntity.setCodeVersion(codeVersion);
        batchEntity.setCodeDirty(codeDirty);
        batchEntity.setPromptVersion(promptVersion);
        batchEntity.setToolVersion(toolVersion);
        batchEntity.setModel(modelId);
        batchEntity.setProfileName(options.profileName());
        batchEntity.setBaseUrl(baseUrl);
        batchEntity.setCurrency(currency);
        batchEntity.setConfigJson(objectMapper.writeValueAsString(safeConfig));
        batchEntity.setTotalAttempts(0);
        batchEntity.setPassedAttempts(0);
        batchEntity.setFailedAttempts(0);
        batchEntity.setTimedOutAttempts(0);
        batchEntity.setErroredAttempts(0);
        batchEntity.setStartedAt(LocalDateTime.now(ZoneOffset.UTC));
        batchEntity.setReportDir(batchDir.toAbsolutePath().toString());
        evalStore.startBatch(batchEntity);

        List<EvalReport.AttemptReport> attempts = new ArrayList<>();
        try {
            for (EvalCase evalCase : selected) {
                EvalCaseVersioner.CaseSnapshot snapshot = caseSnapshots.get(evalCase.getId());
                int repeats =
                    options.repeatOverride() != null && options.repeatOverride() > 0
                        ? options.repeatOverride()
                        : Math.max(1, evalCase.getRepeat());
                for (int attempt = 1; attempt <= repeats; attempt++) {
                    log.info("Running eval case={} attempt={}/{}", evalCase.getId(), attempt, repeats);
                    EvalReport.AttemptReport report =
                        runAttempt(evalCase, snapshot, attempt, batchMeta, batchDir, options, modelConfig);
                    evalStore.saveAttempt(EvalAttemptCodec.toEntity(report, objectMapper));
                    attempts.add(report);
                }
            }

            EvalComparison.BatchSnapshot currentSnapshot =
                new EvalComparison.BatchSnapshot(batchMeta, attempts);
            BaselineResolution resolved = resolveBaseline(currentSnapshot, options);
            EvalComparison.ComparisonReport comparison = resolved.comparison();
            EvalReport.SuiteReport legacyBaseline = resolved.legacySuiteReport();

            EvalReport.SuiteReport suiteReport =
                EvalReportSummary.summarize(batchMeta, attempts, comparison);

            batchEntity.setStatus("COMPLETED");
            batchEntity.setTotalAttempts(suiteReport.totalAttempts());
            batchEntity.setPassedAttempts(suiteReport.passed());
            batchEntity.setFailedAttempts(suiteReport.failed());
            batchEntity.setTimedOutAttempts(suiteReport.timedOut());
            batchEntity.setErroredAttempts(suiteReport.errored());
            batchEntity.setBaselineBatchId(comparison == null ? null : comparison.baselineBatchId());
            batchEntity.setBaselineSelectionMode(comparison == null ? "NONE" : comparison.selectionMode());
            batchEntity.setBaselineReason(comparison == null ? null : comparison.baselineReason());
            batchEntity.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
            evalStore.finishBatch(batchEntity);

            EvalReportFiles.writeAll(batchDir, suiteReport, attempts, legacyBaseline, objectMapper);
            System.out.println(EvalReportRenderer.renderMarkdown(suiteReport, legacyBaseline));
            System.out.println("Report saved to: " + batchDir.toAbsolutePath());
            return suiteReport;
        } catch (IOException | RuntimeException exception) {
            batchEntity.setStatus("FAILED");
            batchEntity.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
            try {
                evalStore.finishBatch(batchEntity);
            } catch (RuntimeException persistenceError) {
                exception.addSuppressed(persistenceError);
            }
            throw exception;
        }
    }

    private BaselineResolution resolveBaseline(
        EvalComparison.BatchSnapshot current, Options options) throws IOException {
        if (!isBlank(options.baselineBatchId())) {
            EvalComparison.BatchSnapshot explicit = loadDbBatch(options.baselineBatchId().trim());
            if (explicit == null) {
                throw new IllegalArgumentException("未在评测库中找到指定基线批次: " + options.baselineBatchId());
            }
            EvalComparison.ComparisonReport cmp =
                EvalComparison.compare(
                    current, explicit, "EXPLICIT", "显式指定评测库基线批次 " + explicit.meta().batchId());
            return new BaselineResolution(cmp, null);
        }

        if (options.compareBaseline() != null) {
            String rawRef = options.compareBaseline().toString();
            EvalComparison.BatchSnapshot dbMatch = loadDbBatch(rawRef);
            if (dbMatch != null) {
                EvalComparison.ComparisonReport cmp =
                    EvalComparison.compare(
                        current, dbMatch, "EXPLICIT", "显式指定评测库基线批次 " + dbMatch.meta().batchId());
                return new BaselineResolution(cmp, null);
            }
            EvalReport.SuiteReport diskSuite = EvalReportFiles.readSuite(options.compareBaseline(), objectMapper);
            List<EvalReport.AttemptReport> diskAttempts =
                EvalReportFiles.readAttemptsFromDir(options.compareBaseline(), objectMapper);
            if (!diskAttempts.isEmpty()) {
                EvalReport.BatchMeta diskMeta =
                    new EvalReport.BatchMeta(
                        diskSuite.batchId(),
                        diskSuite.experimentName(),
                        diskSuite.experimentNotes(),
                        diskSuite.codeVersion(),
                        diskSuite.codeDirty(),
                        diskSuite.promptVersion(),
                        diskSuite.toolVersion(),
                        diskSuite.model(),
                        diskSuite.profileName(),
                        diskSuite.baseUrl(),
                        diskSuite.currency(),
                        diskSuite.config());
                EvalComparison.ComparisonReport cmp =
                    EvalComparison.compare(
                        current,
                        new EvalComparison.BatchSnapshot(diskMeta, diskAttempts),
                        "EXPLICIT",
                        "显式指定文件基线批次 " + diskSuite.batchId());
                return new BaselineResolution(cmp, diskSuite);
            }
            return new BaselineResolution(
                EvalComparison.noBaseline(current, "文件基线缺少单次尝试明细，仅展示总通过率对比"), diskSuite);
        }

        if (options.skipAutoBaseline()) {
            return new BaselineResolution(
                EvalComparison.noBaseline(current, "已跳过自动基线对比（--no-baseline）"), null);
        }

        List<EvalBatchEntity> history =
            evalStore.findCompletedBatchesExcluding(current.meta().batchId());
        List<EvalComparison.BatchSnapshot> candidates = new ArrayList<>(history.size());
        for (EvalBatchEntity batch : history) {
            candidates.add(loadDbBatch(batch));
        }
        EvalComparison.SelectionResult selection = EvalComparison.selectBaseline(current, candidates);
        if (selection.selected() == null) {
            return new BaselineResolution(EvalComparison.noBaseline(current, selection.reason()), null);
        }
        return new BaselineResolution(
            EvalComparison.compare(current, selection.selected(), selection.mode(), selection.reason()),
            null);
    }

    private EvalComparison.BatchSnapshot loadDbBatch(String batchId) throws IOException {
        EvalBatchEntity batch = evalStore.findBatch(batchId);
        return batch == null ? null : loadDbBatch(batch);
    }

    private EvalComparison.BatchSnapshot loadDbBatch(EvalBatchEntity batch) throws IOException {
        EvalReport.BatchMeta meta = EvalAttemptCodec.toBatchMeta(batch, objectMapper);
        List<EvalReport.AttemptReport> attempts = new ArrayList<>();
        for (var entity : evalStore.findAttemptsByBatch(batch.getBatchId())) {
            attempts.add(EvalAttemptCodec.fromEntity(entity, batch.getBaseUrl(), objectMapper));
        }
        return new EvalComparison.BatchSnapshot(meta, attempts);
    }

    private EvalReport.AttemptReport runAttempt(
        EvalCase evalCase,
        EvalCaseVersioner.CaseSnapshot snapshot,
        int attempt,
        EvalReport.BatchMeta batchMeta,
        Path batchDir,
        Options options,
        EvalModelConfig modelConfig) {
        long wallStart = System.nanoTime();
        List<Long> rootRunIds = new ArrayList<>();
        String lastRunStatus = "UNKNOWN";
        int totalRounds = 0;
        AgentLoop.Metrics totalMetrics = AgentLoop.Metrics.ZERO;
        String finalResponse = "";
        int timeoutSec = resolveTimeoutSeconds(options, evalCase);
        String evidencePath =
            batchDir
                .resolve(evalCase.getId())
                .resolve("attempt-" + attempt + ".json")
                .toAbsolutePath()
                .toString();

        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            SeededEnv env = seedEnvironment(evalCase, options.evalsDir());
            Map<String, String> initialContents = snapshotMemories(env);
            AtomicBoolean timedOut = new AtomicBoolean(false);

            List<EvalCase.Turn> turns = evalCase.effectiveTurns();
            for (int i = 0; i < turns.size(); i++) {
                EvalCase.Turn turn = turns.get(i);
                Long actorId =
                    "PROJECT_MEMBER".equalsIgnoreCase(turn.getActorRole())
                        ? env.memberUserId()
                        : env.adminUserId();
                AgentChatService.TaskRun task =
                    AgentChatService.TaskRun.forTask(
                        env.agentId(),
                        env.projectId(),
                        env.defaultTopicId(),
                        actorId,
                        turn.isDirect());
                final Thread worker = Thread.currentThread();
                ScheduledFuture<?> timeoutTask =
                    timeoutSec > 0
                        ? timer.schedule(
                            () -> {
                                timedOut.set(true);
                                worker.interrupt();
                            },
                            timeoutSec,
                            TimeUnit.SECONDS)
                        : null;
                AgentChatService.Outcome outcome;
                try {
                    outcome = agentChatService.runTask(task, turn.getInstruction());
                } finally {
                    if (timeoutTask != null) {
                        timeoutTask.cancel(false);
                    }
                }
                Long lastRunId = outcome.runId();
                if (lastRunId != null) {
                    rootRunIds.add(lastRunId);
                }
                lastRunStatus = outcome.status().name();
                finalResponse = outcome.text();
                totalRounds += outcome.rounds();
                totalMetrics = totalMetrics.plus(outcome.metrics());

                if (timedOut.get()) {
                    Thread.interrupted();
                    if (outcome.runId() != null) {
                        agentRunService.cancelRoot(outcome.runId());
                    }
                    List<AgentRunToolEntity> allTools = collectDeduplicatedTools(rootRunIds);
                    List<String> timeoutEvidence = new ArrayList<>();
                    timeoutEvidence.add("超过运行时限 " + timeoutSec + "s，已触发取消");
                    List<EvalReport.CheckResult> timeoutChecks = new ArrayList<>();
                    List<EvalReport.CriterionResult> timeoutCriteria = new ArrayList<>();
                    if (env.codingRepoDir() != null
                        && evalCase.getInitialState() != null
                        && evalCase.getInitialState().getCodingRepo() != null) {
                        EvalGrader.GradingResult diag =
                            EvalGrader.grade(
                                evalCase,
                                new EvalGrader.GradingContext(
                                    finalResponse,
                                    allTools,
                                    initialContents,
                                    snapshotMemories(env),
                                    env.codingRepoDir(),
                                    env.baseSha(),
                                    options.evalsDir(),
                                    evalCase.getInitialState().getCodingRepo(),
                                    options.judgeModel()));
                        timeoutChecks.addAll(diag.checks());
                        timeoutCriteria.addAll(diag.criteria());
                        timeoutEvidence.addAll(diag.evidence());
                    }
                    var timeout = new EvalGrader.GradingResult(
                        EvalReport.Verdict.TIMEOUT, "TIMEOUT", "超过运行时限 " + timeoutSec + "s，已触发取消",
                        timeoutChecks, timeoutCriteria, timeoutEvidence);
                    return buildAttemptReport(batchMeta, snapshot, attempt, evidencePath, modelConfig,
                        new AttemptRun(rootRunIds, RunStatus.CANCELLED.name(), elapsedMs(wallStart),
                            totalMetrics, totalRounds, allTools, finalResponse), timeout);
                }
                if (outcome.status() == RunStatus.FAILED) {
                    FailureCode failureCode = loadFailureCode(lastRunId);
                    String upstreamError =
                        classifyUpstreamEnvironmentError(outcome.status(), failureCode, finalResponse);
                    if (upstreamError != null) {
                        List<AgentRunToolEntity> allTools = collectDeduplicatedTools(rootRunIds);
                        return buildAttemptReport(
                            batchMeta,
                            snapshot,
                            attempt,
                            evidencePath,
                            modelConfig,
                            new AttemptRun(
                                rootRunIds,
                                lastRunStatus,
                                elapsedMs(wallStart),
                                totalMetrics,
                                totalRounds,
                                allTools,
                                finalResponse),
                            new EvalGrader.GradingResult(
                                EvalReport.Verdict.ERROR,
                                "UPSTREAM_API_ERROR",
                                upstreamError,
                                List.of(),
                                List.of(),
                                List.of(upstreamError)));
                    }
                }
                if (i + 1 < turns.size()) {
                    appendHistory(
                        env.defaultTopicId(), env.nextSeq(), actorId, null, "USER", turn.getInstruction());
                    appendHistory(
                        env.defaultTopicId(), env.nextSeq(), null, env.agentId(), "AGENT", finalResponse);
                }
            }

            List<AgentRunToolEntity> allTools = collectDeduplicatedTools(rootRunIds);
            Map<String, String> finalContents = snapshotMemories(env);
            EvalGrader.GradingResult graded;
            try {
                graded =
                    EvalGrader.grade(
                        evalCase,
                        new EvalGrader.GradingContext(
                            finalResponse,
                            allTools,
                            initialContents,
                            finalContents,
                            env.codingRepoDir(),
                            env.baseSha(),
                            options.evalsDir(),
                            evalCase.getInitialState().getCodingRepo(),
                            options.judgeModel()));
            } catch (Exception graderException) {
                log.error(
                    "Eval grader error on case={} attempt={}", evalCase.getId(), attempt, graderException);
                String msg =
                    "判分器异常: "
                        + graderException.getClass().getSimpleName()
                        + ": "
                        + graderException.getMessage();
                graded = new EvalGrader.GradingResult(EvalReport.Verdict.ERROR, "GRADER_ERROR", msg,
                    List.of(), List.of(), List.of(msg));
            }

            return buildAttemptReport(batchMeta, snapshot, attempt, evidencePath, modelConfig,
                new AttemptRun(rootRunIds, lastRunStatus, elapsedMs(wallStart),
                    totalMetrics, totalRounds, allTools, finalResponse), graded);
        } catch (Exception exception) {
            log.error("Eval environment error on case={} attempt={}", evalCase.getId(), attempt, exception);
            List<AgentRunToolEntity> allTools;
            try {
                allTools = collectDeduplicatedTools(rootRunIds);
            } catch (org.springframework.dao.DataAccessException unavailable) {
                log.error("评测异常后无法读取工具记录，批次 {}，用例 {}", batchMeta.batchId(), snapshot.caseId(), unavailable);
                allTools = List.of();
            }
            String msg =
                "评测环境异常: "
                    + exception.getClass().getSimpleName()
                    + ": "
                    + exception.getMessage();
            return buildAttemptReport(batchMeta, snapshot, attempt, evidencePath, modelConfig,
                new AttemptRun(rootRunIds, lastRunStatus, elapsedMs(wallStart),
                    totalMetrics, totalRounds, allTools, finalResponse),
                new EvalGrader.GradingResult(EvalReport.Verdict.ERROR, "ENVIRONMENT_ERROR", msg,
                    List.of(), List.of(), List.of(msg)));
        } finally {
            timer.shutdownNow();
        }
    }



    /**
     * 汇总多轮根运行及其所有子 Agent 运行的工具明细，按 (runId, toolCallId) 去重。
     */
    private List<AgentRunToolEntity> collectDeduplicatedTools(List<Long> rootRunIds) {
        if (rootRunIds == null || rootRunIds.isEmpty()) {
            return List.of();
        }
        Set<Long> allRunIds = new LinkedHashSet<>(rootRunIds);
        List<AgentRunEntity> children = agentRunMapper.selectChildrenByParentIds(rootRunIds);
        if (children != null) {
            for (AgentRunEntity child : children) {
                if (child.getId() != null) {
                    allRunIds.add(child.getId());
                }
            }
        }
        List<AgentRunToolEntity> rows = agentRunToolMapper.byRunIds(allRunIds);
        return EvalToolStats.deduplicate(rows);
    }

    private record AttemptRun(
        List<Long> rootRunIds, String status, long wallMs, AgentLoop.Metrics metrics,
        int rounds, List<AgentRunToolEntity> tools, String finalResponse) {}

    private EvalReport.AttemptReport buildAttemptReport(
        EvalReport.BatchMeta batchMeta,
        EvalCaseVersioner.CaseSnapshot snapshot,
        int attempt,
        String evidencePath,
        EvalModelConfig modelConfig,
        AttemptRun run,
        EvalGrader.GradingResult grade) {
        boolean hasRunData = !run.rootRunIds().isEmpty();
        AgentLoop.Metrics metrics = run.metrics();
        EvalToolStats.ToolSummary toolSummary = EvalToolStats.summarize(run.tools());

        boolean hasUsage =
            hasRunData
                && (metrics.promptTokens() > 0
                    || metrics.completionTokens() > 0
                    || metrics.cachedTokens() > 0
                    || metrics.reasoningTokens() > 0);
        Long promptTokens = hasUsage ? metrics.promptTokens() : null;
        Long cachedTokens = hasUsage ? metrics.cachedTokens() : null;
        Long completionTokens = hasUsage ? metrics.completionTokens() : null;
        Long reasoningTokens = hasUsage ? metrics.reasoningTokens() : null;
        Double cacheHitRate =
            hasUsage && metrics.promptTokens() > 0
                ? (double) metrics.cachedTokens() / metrics.promptTokens()
                : null;
        Double estimatedCost =
            hasUsage
                ? modelConfig.estimateCostOptional(batchMeta.model(), batchMeta.profileName(), metrics)
                : null;

        Long ttftMs = hasRunData ? metrics.ttftMs() : null;
        Long modelTimeMs = hasRunData ? metrics.modelTimeMs() : null;
        Long toolTimeMs = hasRunData ? metrics.toolTimeMs() : null;
        Integer rounds = hasRunData ? run.rounds() : null;

        List<EvalReport.CriterionResult> safeCriteria = grade.criteria();
        int cPass =
            (int)
                safeCriteria.stream()
                    .filter(c -> c.status() == EvalReport.CriterionStatus.PASS)
                    .count();
        int cFail =
            (int)
                safeCriteria.stream()
                    .filter(c -> c.status() == EvalReport.CriterionStatus.FAIL)
                    .count();
        int cNotRun =
            (int)
                safeCriteria.stream()
                    .filter(c -> c.status() == EvalReport.CriterionStatus.NOT_RUN)
                    .count();
        int cTotal = safeCriteria.size();
        Double cRate = cTotal == 0 ? null : (double) cPass / cTotal;

        return new EvalReport.AttemptReport(
            batchMeta.batchId(),
            batchMeta.experimentName(),
            snapshot.caseId(),
            snapshot.caseVersion(),
            snapshot.suite(),
            attempt,
            hasRunData ? run.rootRunIds().getLast() : null,
            List.copyOf(run.rootRunIds()),
            run.status(),
            grade.verdict(),
            grade.failureCategory(),
            grade.failureSummary(),
            batchMeta.model(),
            batchMeta.baseUrl(),
            batchMeta.codeVersion(),
            batchMeta.promptVersion(),
            batchMeta.toolVersion(),
            run.wallMs(),
            ttftMs,
            modelTimeMs,
            toolTimeMs,
            rounds,
            toolSummary.total(),
            toolSummary.succeeded(),
            toolSummary.failed(),
            toolSummary.undetermined(),
            toolSummary.successRate(),
            toolSummary.byTool(),
            promptTokens,
            cachedTokens,
            cacheHitRate,
            completionTokens,
            reasoningTokens,
            estimatedCost,
            batchMeta.currency(),
            run.finalResponse(),
            cPass,
            cFail,
            cNotRun,
            cTotal,
            cRate,
            safeCriteria,
            grade.checks(),
            grade.evidence(),
            evidencePath);
    }

    private SeededEnv seedEnvironment(EvalCase evalCase, Path evalsDir)
        throws IOException, InterruptedException {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long adminId = createUser("eval-admin-" + tag + "@qgents.local", "EvalAdmin");
        Long memberId = createUser("eval-member-" + tag + "@qgents.local", "EvalMember");
        TeamCreateRequest teamReq = new TeamCreateRequest();
        teamReq.setName("EvalTeam-" + tag);
        TeamResponse team = teamService.create(adminId, teamReq);
        Long teamId = Long.parseLong(team.getId());

        ProjectCreateRequest projectReq = new ProjectCreateRequest();
        projectReq.setName("EvalProject-" + evalCase.getId() + "-" + tag);
        projectReq.setDescription("Automated eval run");
        ProjectResponse project = projectService.create(adminId, teamId, projectReq);
        Long projectId = Long.parseLong(project.getId());
        addTeamAndProjectMember(teamId, projectId, memberId);

        TopicResponse defaultTopic =
            groupService.ensureProjectTopic(projectId, adminId, project.getName());
        Long defaultTopicId = Long.parseLong(defaultTopic.getId());
        AgentEntity agent = agentService.defaultAgent(projectId);
        EvalCase.InitialState state = evalCase.getInitialState();
        if (state != null) {
            if (state.getProjectMemory() != null && !state.getProjectMemory().isBlank()) {
                projectMemoryService.update(
                    adminId, projectId, EvalCaseVersioner.resolveText(evalsDir, state.getProjectMemory()));
            }
            if (state.getTopicMemory() != null && !state.getTopicMemory().isBlank()) {
                groupMemoryService.writeByAgent(
                    projectId,
                    defaultTopicId,
                    EvalCaseVersioner.resolveText(evalsDir, state.getTopicMemory()));
            }
            if (state.getAgentMemory() != null && !state.getAgentMemory().isBlank()) {
                agentMemoryService.save(
                    projectId,
                    agent.getId(),
                    EvalCaseVersioner.resolveText(evalsDir, state.getAgentMemory()));
            }
        }

        long[] seq = {0L};
        if (state != null && state.getTopicHistory() != null) {
            for (EvalCase.HistoryMessage msg : state.getTopicHistory()) {
                boolean isAgent = "AGENT".equalsIgnoreCase(msg.getSender());
                appendHistory(
                    defaultTopicId,
                    ++seq[0],
                    isAgent ? null : adminId,
                    isAgent ? agent.getId() : null,
                    isAgent ? "AGENT" : "USER",
                    msg.getText());
            }
        }

        if (state != null && state.getOtherTopics() != null) {
            for (EvalCase.OtherTopicSpec other : state.getOtherTopics()) {
                Long creator = other.isRequesterInTopic() ? adminId : memberId;
                TopicCreateRequest req = new TopicCreateRequest();
                req.setTitle(other.getName());
                if (other.isAgentInTopic()) {
                    req.setAgentIds(List.of(agent.getId()));
                }
                if (other.isRequesterInTopic() && !creator.equals(adminId)) {
                    req.setUserIds(List.of(adminId));
                }
                TopicResponse created = groupService.create(creator, projectId, req);
                Long otherTopicId = Long.parseLong(created.getId());
                if (other.getTopicMemory() != null && !other.getTopicMemory().isBlank()) {
                    groupMemoryService.writeByAgent(
                        projectId,
                        otherTopicId,
                        EvalCaseVersioner.resolveText(evalsDir, other.getTopicMemory()));
                }
                long otherSeq = 0;
                for (EvalCase.HistoryMessage msg : other.getHistory()) {
                    boolean isAgent = "AGENT".equalsIgnoreCase(msg.getSender());
                    appendHistory(
                        otherTopicId,
                        ++otherSeq,
                        isAgent ? null : creator,
                        isAgent ? agent.getId() : null,
                        isAgent ? "AGENT" : "USER",
                        msg.getText());
                }
            }
        }

        if (state != null && state.getSkills() != null && !state.getSkills().isEmpty()) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            for (EvalCase.SkillSpec spec : state.getSkills()) {
                SkillEntity skill = new SkillEntity();
                skill.setProjectId(projectId);
                skill.setCreatedBy(adminId);
                skill.setName(spec.getName());
                skill.setDescription(spec.getDescription());
                skill.setContent(EvalCaseVersioner.resolveText(evalsDir, spec.getContent()));
                skill.setVisibility(
                    spec.getVisibility() == null || spec.getVisibility().isBlank()
                        ? "PROJECT_SHARED"
                        : spec.getVisibility().trim());
                skill.setStatus("PUBLISHED");
                skill.setReviewerId(adminId);
                skill.setReviewedAt(now);
                skill.setCreatedAt(now);
                skill.setUpdatedAt(now);
                skillMapper.insert(skill);
            }
        }

        Path codingRepoDir = null;
        String baseSha = null;
        if (state != null && state.getCodingRepo() != null) {
            WorkspaceEntity ws = workspaceService.ensureForTopic(projectId, defaultTopicId);
            Path wsDir = directoryService.workspace(projectId, WorkspaceService.directoryName(ws));
            codingRepoDir = wsDir.resolve(state.getCodingRepo().getTargetDir());
            baseSha =
                LocalCodingRepoMaterializer.materializeRepo(
                    evalsDir.resolve(state.getCodingRepo().getFixtureDir()), codingRepoDir);
        }
        if (state != null && state.getExtraWorkspaces() != null && !state.getExtraWorkspaces().isEmpty()) {
            for (EvalCase.ExtraWorkspaceSpec extra : state.getExtraWorkspaces()) {
                WorkspaceEntity extraWs = workspaceService.create(projectId);
                if (extra.getCodingRepo() != null) {
                    Path extraDir =
                        directoryService.workspace(projectId, WorkspaceService.directoryName(extraWs));
                    LocalCodingRepoMaterializer.materializeRepo(
                        evalsDir.resolve(extra.getCodingRepo().getFixtureDir()),
                        extraDir.resolve(extra.getCodingRepo().getTargetDir()));
                }
            }
        }

        return new SeededEnv(
            adminId, memberId, projectId, defaultTopicId, agent.getId(), codingRepoDir, baseSha, seq);
    }

    private Map<String, String> snapshotMemories(SeededEnv env) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put(
            "project_memory",
            projectMemoryService.get(env.adminUserId(), env.projectId()).getContent());
        map.put(
            "topic_memory",
            groupMemoryService.read(env.projectId(), env.defaultTopicId()).getContent());
        map.put("agent_memory", agentMemoryService.view(env.projectId(), env.agentId()));
        return map;
    }

    private Long createUser(String email, String displayName) {
        UserEntity user = new UserEntity();
        user.setEmail(email);
        user.setDisplayName(displayName);
        user.setPasswordHash("eval-noop");
        user.setStatus("ACTIVE");
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        userMapper.insert(user);
        return user.getId();
    }

    private void appendHistory(
        Long topicId,
        long sequenceNo,
        Long authorUserId,
        Long senderAgentId,
        String senderType,
        String text)
        throws IOException {
        MessageEntity msg = new MessageEntity();
        msg.setTopicId(topicId);
        msg.setSequenceNo(sequenceNo);
        msg.setAuthorUserId(authorUserId);
        msg.setSenderAgentId(senderAgentId);
        msg.setSenderType(senderType);
        msg.setMessageType("TEXT");
        msg.setContent(objectMapper.writeValueAsString(Map.of("text", text == null ? "" : text)));
        msg.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        messageMapper.insert(msg);
    }

    private void addTeamAndProjectMember(Long teamId, Long projectId, Long userId) {
        TeamMemberEntity teamMember = new TeamMemberEntity();
        teamMember.setTeamId(teamId);
        teamMember.setUserId(userId);
        teamMember.setRole("TEAM_MEMBER");
        teamMemberMapper.insert(teamMember);

        ProjectMemberEntity projectMember = new ProjectMemberEntity();
        projectMember.setProjectId(projectId);
        projectMember.setUserId(userId);
        projectMember.setRole("PROJECT_MEMBER");
        projectMemberMapper.insert(projectMember);
    }

    private FailureCode loadFailureCode(Long runId) {
        if (runId == null) return null;
        AgentRunEntity row = agentRunMapper.selectById(runId);
        return row == null ? null : row.getFailureCode();
    }

    /**
     * 按 suite 与逗号分隔的 caseId 过滤列表筛选待执行的评测用例。
     */
    public static List<EvalCase> selectCases(
        List<EvalCase> allCases, String suite, String caseFilter) {
        return allCases.stream()
            .filter(c -> matchesCaseFilter(c.getId(), caseFilter))
            .filter(
                c ->
                    suite == null
                        || "all".equalsIgnoreCase(suite)
                        || suite.equalsIgnoreCase(c.getSuite()))
            .toList();
    }

    /**
     * 区分上游模型基础设施故障（结构化 FailureCode、OpenAI SDK HTTP 401/402/403/429/5xx、网络不可达）与业务失败，
     * 避免将外部 API 环境故障计入有效通过率分母。
     */
    private static String classifyUpstreamEnvironmentError(
        RunStatus status, FailureCode failureCode, String responseText) {
        if (status != RunStatus.FAILED) {
            return null;
        }
        if (failureCode != null && failureCode.upstreamRetryable()) {
            return "上游模型环境故障 [" + failureCode.name() + "]: " + (responseText == null ? "" : responseText);
        }
        if (responseText == null || responseText.isBlank()) {
            return null;
        }
        Matcher sdkStatus = OPENAI_SDK_STATUS.matcher(responseText);
        if (sdkStatus.find()) {
            int httpStatus = Integer.parseInt(sdkStatus.group(1));
            if (UPSTREAM_HTTP_STATUSES.contains(httpStatus) || (httpStatus >= 500 && httpStatus < 600)) {
                return "上游模型环境故障 [HTTP " + httpStatus + "]: " + responseText;
            }
        }
        if (responseText.contains("java.net.ConnectException")
            || responseText.contains("java.net.UnknownHostException")) {
            return "上游模型环境故障: " + responseText;
        }
        return null;
    }

    private static boolean matchesCaseFilter(String caseId, String caseFilter) {
        if (caseFilter == null || caseFilter.isBlank()) {
            return true;
        }
        for (String token : caseFilter.split(",")) {
            if (token.trim().equals(caseId)) {
                return true;
            }
        }
        return false;
    }

    static int resolveTimeoutSeconds(Options options, EvalCase evalCase) {
        if (options.timeoutOverride() != null) {
            return options.timeoutOverride() <= 0 ? 0 : options.timeoutOverride();
        }
        return evalCase.getTimeoutSeconds() <= 0 ? 0 : Math.max(10, evalCase.getTimeoutSeconds());
    }

    private static Map<String, Object> sanitizeConfig(Options options) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (options.configSnapshot() != null) {
            for (Map.Entry<String, Object> entry : options.configSnapshot().entrySet()) {
                String lower = entry.getKey().toLowerCase(Locale.ROOT);
                if (lower.contains("secret")
                    || lower.contains("password")
                    || lower.contains("apikey")
                    || lower.contains("api_key")
                    || lower.contains("api-key")
                    || (lower.contains("token") && !lower.contains("maxtoken") && !lower.contains("max_token") && !lower.contains("max-token"))) {
                    continue;
                }
                if (entry.getValue() != null) {
                    safe.put(entry.getKey(), entry.getValue());
                }
            }
        }
        if (options.timeoutOverride() != null) {
            safe.put("timeoutOverride", options.timeoutOverride());
        }
        if (options.repeatOverride() != null) {
            safe.put("repeatOverride", options.repeatOverride());
        }
        return safe;
    }

    private static GitInfo detectGitInfo() {
        try {
            String sha = execGit("rev-parse", "--short=12", "HEAD");
            String status = execGit("status", "--porcelain");
            if (isBlank(sha)) {
                return new GitInfo(null, null);
            }
            return new GitInfo(sha.trim(), status != null && !status.isBlank());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("获取 Git 版本时被中断", interrupted);
        } catch (IOException unavailable) {
            log.warn("无法读取 Git 版本，评测版本信息将标记为未知", unavailable);
            return new GitInfo(null, null);
        }
    }

    private static String execGit(String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] out = p.getInputStream().readAllBytes();
        boolean done = p.waitFor(5, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            return null;
        }
        return p.exitValue() == 0 ? new String(out, StandardCharsets.UTF_8) : null;
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) return "model";
        return value.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private record GitInfo(String commitSha, Boolean dirty) {}

    private record BaselineResolution(
        EvalComparison.ComparisonReport comparison, EvalReport.SuiteReport legacySuiteReport) {}

    private record SeededEnv(
        Long adminUserId,
        Long memberUserId,
        Long projectId,
        Long defaultTopicId,
        Long agentId,
        Path codingRepoDir,
        String baseSha,
        long[] sequenceCounter) {
        long nextSeq() {
            return ++sequenceCounter[0];
        }
    }
}
