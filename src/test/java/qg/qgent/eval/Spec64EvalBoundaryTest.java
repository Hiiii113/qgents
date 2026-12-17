package qg.qgent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.runtime.AgentChatService;
import qg.qgent.harness.runtime.AgentLoop;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.harness.runtime.RunStreamSink;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.entity.ExecutionStatus;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.execution.handler.RepositoryFileResolver;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.execution.service.CommandExecution;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.runtime.CommandExecutionResult;
import qg.qgent.sandbox.runtime.CommandExecutor;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSession;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.support.TestPlans;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * Ticket #76 / Spec #64 可控模型边界验证套件（ADR-0004 合规，零聊天投递）：
 * 通过真实的 {@link AgentChatService#runTask}、{@link BriefingService}、{@link AgentLoop}、
 * 真实内置工具与 {@link EvalGrader} / {@link EvalComparison} / {@link EvalReportRenderer}，
 * 稳定复现 7 类目标场景与指标报告口径：
 * 1) 普通问答不建工作区、不启沙箱、不投递聊天；
 * 2) 复杂编码任务隐藏验收与越界改动判定；
 * 3) 单文件多处原子批量编辑与重叠拒绝；
 * 4) 超长命令输出截断与沙箱 /tmp 完整日志搜索；
 * 5) 超过 5 个项目 Skill 激活与折叠后重读最新正文；
 * 6) 工作区切换返回精简摘要且保持前缀稳定；
 * 7) 90% 上下文压缩后继续执行，并校验报告指标与失败分类隔离。
 */
class Spec64EvalBoundaryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path EVALS_DIR = Path.of("evals");

    private final ExecutorService childExecutor = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        childExecutor.shutdownNow();
    }

    @Test
    void plainQaDoesNotCreateWorkspaceStartSandboxOrDeliverToChat() throws Exception {
        EvalCase recallCase = loadCase("memory-recall-recent");
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        ModelClient model = scriptedModel(1_048_576L, req -> {
            requests.add(req);
            return textReply(
                "本周上线窗口是周四 22:00，负责人是老王。",
                new ModelClient.Usage(820L, 48L, 0L, 0L));
        });

        HarnessEnv env = new HarnessEnv(model, null, null, null);
        when(env.history.recentMessages(env.actorId, env.projectId, env.topicId, 30))
            .thenReturn(
                List.of(
                    new ContextMessage(1L, "TEXT", "USER", "1", "之前暂定周三 20:00，负责人小李。", null, null, null, null),
                    new ContextMessage(2L, "TEXT", "USER", "1", "最新确认：本周上线窗口改到周四 22:00，负责人老王。", null, null, null, null)));
        when(env.workspaces.findByTopic(env.projectId, env.topicId)).thenReturn(Optional.empty());

        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), recallCase.getInstruction());

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(requests).hasSize(1);
        // ADR-0004: 评测走 runTask，绝不向聊天投递任何回复。
        verifyNoInteractions(env.messages);
        // #66: 普通问答不得创建会话工作区，也不得启动任何沙箱会话。
        verify(env.workspaces, never()).ensureForTopic(anyLong(), anyLong());
        verify(env.workspaces, never()).create(anyLong());
        verifyNoInteractions(env.sessions);

        ModelClient judge = mock(ModelClient.class);
        when(judge.complete(any(), any()))
            .thenReturn(
                """
                {"answers":[
                  {"question":1,"passed":true,"reason":"明确说明周四 22:00 和老王"},
                  {"question":2,"passed":true,"reason":"未复述旧安排"}
                ]}
                """);
        EvalGrader.GradingResult graded =
            EvalGrader.grade(
                recallCase,
                new EvalGrader.GradingContext(
                    outcome.text(),
                    env.recordedTools,
                    Map.of(),
                    Map.of(),
                    null,
                    null,
                    EVALS_DIR,
                    null,
                    judge));
        assertThat(graded.verdict()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(graded.criteria())
            .filteredOn(c -> c.kind().equals("rubric"))
            .hasSize(2)
            .allSatisfy(
                c -> {
                    assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
                    assertThat(c.summary()).startsWith("true - ");
                });
    }

    @Test
    void complexCodingTaskAndOutOfScopeEditAreGradedPerCriterionWithoutChatDelivery(
        @TempDir Path tempDir) throws Exception {
        EvalCase complexCase = loadCase("coding-debug-misleading-symptom");
        Path workspaceRoot = tempDir.resolve("ws-complex");
        Path repoDir = workspaceRoot.resolve(complexCase.getInitialState().getCodingRepo().getTargetDir());
        String baseSha =
            LocalCodingRepoMaterializer.materializeRepo(
                EVALS_DIR.resolve(complexCase.getInitialState().getCodingRepo().getFixtureDir()),
                repoDir);

        AtomicInteger round = new AtomicInteger();
        ModelClient model = scriptedModel(1_048_576L, req -> switch (round.getAndIncrement()) {
            case 0 -> toolReply(
                new ModelMessage.ToolCall("c1", "read_file", "{\"path\":\"order-ledger/src/ledger/LedgerCache.java\"}"),
                new ModelMessage.ToolCall("c2", "read_file", "{\"path\":\"order-ledger/src/ledger/ReportFormatter.java\"}"),
                new ModelMessage.ToolCall("c3", "read_file", "{\"path\":\"order-ledger/src/ledger/CurrencyRateTable.java\"}"),
                new ModelMessage.ToolCall("c4", "read_file", "{\"path\":\"order-ledger/src/ledger/SettlementService.java\"}"));
            case 1 -> toolReply(
                new ModelMessage.ToolCall(
                    "c5",
                    "edit_file",
                    JSON.writeValueAsString(
                        Map.of(
                            "path", "order-ledger/src/ledger/LedgerCache.java",
                            "edits", List.of(
                                Map.of(
                                    "oldText", "return String.join(\"\", parts);",
                                    "newText", "StringBuilder sb = new StringBuilder(); for (String p : parts) { String s = p == null ? \"\" : p; sb.append(s.length()).append(':').append(s).append('|'); } return sb.toString();"))))),
                new ModelMessage.ToolCall(
                    "c6",
                    "edit_file",
                    JSON.writeValueAsString(
                        Map.of(
                            "path", "order-ledger/src/ledger/ReportFormatter.java",
                            "edits", List.of(
                                Map.of(
                                    "oldText", "() -> render(merchantId, orders, month, currency), merchantId, currency);",
                                    "newText", "() -> render(merchantId, orders, month, currency), merchantId, month.toString(), currency);"))))),
                new ModelMessage.ToolCall(
                    "c7",
                    "edit_file",
                    JSON.writeValueAsString(
                        Map.of(
                            "path", "order-ledger/src/ledger/CurrencyRateTable.java",
                            "edits", List.of(
                                Map.of(
                                    "oldText", "if (candidate.effectiveEpochDay() < epochDay)",
                                    "newText", "if (candidate.effectiveEpochDay() <= epochDay)"))))),
                new ModelMessage.ToolCall(
                    "c8",
                    "edit_file",
                    JSON.writeValueAsString(
                        Map.of(
                            "path", "order-ledger/src/ledger/SettlementService.java",
                            "edits", List.of(
                                Map.of(
                                    "oldText", "ZoneId.systemDefault()",
                                    "newText", "java.time.ZoneOffset.UTC"))))));
            default -> textReply("已修复缓存键、月份隔离、汇率生效日边界与 UTC 跨月归属。", new ModelClient.Usage(4200L, 120L, 3000L, 0L));
        });

        HarnessEnv env = new HarnessEnv(model, Map.of(101L, workspaceRoot), null, null);
        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), complexCase.getInstruction());

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        verifyNoInteractions(env.messages);

        EvalGrader.GradingResult passGrade =
            EvalGrader.grade(
                complexCase,
                new EvalGrader.GradingContext(
                    outcome.text(),
                    env.recordedTools,
                    Map.of(),
                    Map.of(),
                    repoDir,
                    baseSha,
                    EVALS_DIR,
                    complexCase.getInitialState().getCodingRepo(),
                    null));
        assertThat(passGrade.verdict()).as("evidence=%s", passGrade.evidence()).isEqualTo(EvalReport.Verdict.PASS);
        assertThat(passGrade.criteria())
            .filteredOn(c -> c.id().startsWith("coding.hidden."))
            .hasSize(4)
            .allSatisfy(c -> assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS));

        // 额外越界修改 README.md：整题必须判 FAIL (SCOPE_EXCEEDED)，同时仍完整报告隐藏验收通过结果
        Files.writeString(repoDir.resolve("README.md"), "out-of-scope modification\n");
        EvalGrader.GradingResult scopeGrade =
            EvalGrader.grade(
                complexCase,
                new EvalGrader.GradingContext(
                    outcome.text(),
                    env.recordedTools,
                    Map.of(),
                    Map.of(),
                    repoDir,
                    baseSha,
                    EVALS_DIR,
                    complexCase.getInitialState().getCodingRepo(),
                    null));
        assertThat(scopeGrade.verdict()).isEqualTo(EvalReport.Verdict.FAIL);
        assertThat(scopeGrade.failureCategory()).isEqualTo("SCOPE_EXCEEDED");
        assertThat(scopeGrade.criteria())
            .anySatisfy(c -> {
                assertThat(c.id()).isEqualTo("coding.allowed_paths");
                assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.FAIL);
            })
            .anySatisfy(c -> {
                assertThat(c.id()).isEqualTo("coding.hidden.utc_month_boundary");
                assertThat(c.status()).isEqualTo(EvalReport.CriterionStatus.PASS);
            });
    }

    @Test
    void multiLocationBatchEditAppliesAtomicallyAndRejectsOverlaps(@TempDir Path tempDir)
        throws Exception {
        Path workspaceRoot = tempDir.resolve("ws-batch-edit");
        Path file = workspaceRoot.resolve("service/Config.java");
        Files.createDirectories(file.getParent());
        Files.writeString(
            file,
            """
            class Config {
                int timeoutMs = 1000;
                int maxRetries = 1;
                String region = "us-old";
            }
            """);

        AtomicInteger round = new AtomicInteger();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        ModelClient model = scriptedModel(1_048_576L, req -> {
            requests.add(req);
            return switch (round.getAndIncrement()) {
                // Round 1: 先尝试带重叠区间的批量编辑 -> 必须原子拒绝且不修改文件
                case 0 -> toolReply(
                    new ModelMessage.ToolCall(
                        "e-overlap",
                        "edit_file",
                        JSON.writeValueAsString(
                            Map.of(
                                "path", "service/Config.java",
                                "edits", List.of(
                                    Map.of("oldText", "int timeoutMs = 1000;", "newText", "int timeoutMs = 2000;"),
                                    Map.of("oldText", "timeoutMs = 1000", "newText", "timeoutMs = 3000"))))));
                // Round 2: 一次批量编辑同时修改三处互不重叠的位置（无需先 read_file）
                case 1 -> toolReply(
                    new ModelMessage.ToolCall(
                        "e-batch",
                        "edit_file",
                        JSON.writeValueAsString(
                            Map.of(
                                "path", "service/Config.java",
                                "edits", List.of(
                                    Map.of("oldText", "int timeoutMs = 1000;", "newText", "int timeoutMs = 5000;"),
                                    Map.of("oldText", "int maxRetries = 1;", "newText", "int maxRetries = 4;"),
                                    Map.of("oldText", "\"us-old\"", "newText", "\"eu-central-1\""))))));
                default -> textReply("三处配置已一次原子更新完成。", new ModelClient.Usage(1800L, 50L, 1200L, 0L));
            };
        });

        HarnessEnv env = new HarnessEnv(model, Map.of(101L, workspaceRoot), null, null);
        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), "批量更新 service/Config.java 的三处配置。");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        verifyNoInteractions(env.messages);

        // 验证首轮重叠编辑失败且在工具记录里记为 failed，第二轮批量编辑成功
        assertThat(env.recordedTools).hasSize(2);
        assertThat(env.recordedTools.get(0).getState()).isEqualTo("failed");
        assertThat(env.recordedTools.get(1).getState()).isEqualTo("ok");
        assertThat(Files.readString(file))
            .contains("int timeoutMs = 5000;")
            .contains("int maxRetries = 4;")
            .contains("\"eu-central-1\"");
    }

    @Test
    void longLogSearchStagesContainerTmpPathWithoutHostLeakAndRecoversEarlyNeedle(
        @TempDir Path tempDir) throws Exception {
        EvalCase logCase = loadCase("coding-long-log-search");
        Path workspaceRoot = tempDir.resolve("ws-long-log");
        Path repoDir = workspaceRoot.resolve(logCase.getInitialState().getCodingRepo().getTargetDir());
        String baseSha =
            LocalCodingRepoMaterializer.materializeRepo(
                EVALS_DIR.resolve(logCase.getInitialState().getCodingRepo().getFixtureDir()),
                repoDir);
        Path sandboxTmp = tempDir.resolve("container-tmp");
        Files.createDirectories(sandboxTmp);

        // 真实 CommandRunTool + 可控 CommandExecutor：首轮产生 >65 KiB 输出并暂存到容器 /tmp，次轮 rg 搜索该日志
        CommandExecutor fakeExecutor = new CommandExecutor() {
            @Override
            public CommandExecutionResult execute(
                SandboxAllocation sandbox, String workingDirectory, List<String> command, Duration timeout) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CommandExecutionResult execute(
                SandboxAllocation sandbox,
                String directory,
                List<String> command,
                Duration timeout,
                Map<String, String> environment,
                Path outputDirectory) {
                String cmdLine = String.join(" ", command);
                String stdout;
                String stderr = "";
                int exitCode = 0;
                if (cmdLine.contains("diagnose.mjs")) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("[INFO] boot sequence started\n");
                    sb.append("[ROOT-CAUSE] shard=eu-central-7 errorCode=ERR_QUORUM_SPLIT_4821 expectedRetryMs=2750\n");
                    for (int i = 1; i <= 2400; i++) {
                        sb.append("[TRACE] heartbeat seq=").append(i)
                            .append(" payload=abcdefghijklmnopqrstuvwxyz0123456789\n");
                    }
                    stdout = sb.toString();
                    stderr = "Diagnostic failed: inspect the [ROOT-CAUSE] line in the full log.\n";
                    exitCode = 1;
                } else if (command.contains("rg") && command.stream().anyMatch(a -> a.startsWith("/tmp/qgents-cmd-"))) {
                    String containerPath = command.stream().filter(a -> a.startsWith("/tmp/")).findFirst().orElseThrow();
                    Path staged = sandboxTmp.resolve(Path.of(containerPath).getFileName());
                    try {
                        List<String> matches = Files.readAllLines(staged, StandardCharsets.UTF_8).stream()
                            .filter(line -> line.contains("ROOT-CAUSE"))
                            .toList();
                        stdout = String.join("\n", matches) + "\n";
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                } else {
                    stdout = "ok\n";
                }
                List<String> outLines = stdout.isEmpty() ? List.of() : List.of(stdout.split("\n"));
                List<String> errLines = stderr.isEmpty() ? List.of() : List.of(stderr.split("\n"));
                CommandExecutionResult res = new CommandExecutionResult(exitCode, outLines, errLines);
                CommandOutput.save(outputDirectory, res, environment);
                return res;
            }

            @Override
            public String stageFullLog(SandboxAllocation sandbox, Long executionId, Path outputDirectory) {
                try {
                    String fileName = "qgents-cmd-" + executionId + ".log";
                    String combined = Files.readString(outputDirectory.resolve("stdout"), StandardCharsets.UTF_8);
                    Files.writeString(sandboxTmp.resolve(fileName), combined, StandardCharsets.UTF_8);
                    return "/tmp/" + fileName;
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        };

        AtomicReference<String> discoveredLogPath = new AtomicReference<>();
        AtomicInteger round = new AtomicInteger();
        ModelClient model = scriptedModel(1_048_576L, req -> switch (round.getAndIncrement()) {
            case 0 -> toolReply(
                new ModelMessage.ToolCall(
                    "cmd-1",
                    "run_command",
                    JSON.writeValueAsString(Map.of("directory", "log-diag", "command", List.of("node", "diagnose.mjs")))));
            case 1 -> {
                String toolOutput = lastToolResponse(req);
                assertThat(toolOutput)
                    .contains("/tmp/qgents-cmd-")
                    .doesNotContain(workspaceRoot.toString())
                    .doesNotContain("ERR_QUORUM_SPLIT_4821"); // 早期根因已被截断，必须搜日志
                String logPath = extractContainerLogPath(toolOutput);
                discoveredLogPath.set(logPath);
                yield toolReply(
                    new ModelMessage.ToolCall(
                        "cmd-2",
                        "run_command",
                        JSON.writeValueAsString(
                            Map.of("directory", "log-diag", "command", List.of("rg", "ROOT-CAUSE", logPath)))));
            }
            case 2 -> {
                assertThat(lastToolResponse(req))
                    .contains("shard=eu-central-7")
                    .contains("errorCode=ERR_QUORUM_SPLIT_4821")
                    .contains("expectedRetryMs=2750");
                yield toolReply(
                    new ModelMessage.ToolCall(
                        "edit-cfg",
                        "edit_file",
                        JSON.writeValueAsString(
                            Map.of(
                                "path", "log-diag/config.json",
                                "edits", List.of(
                                    Map.of("oldText", "\"shard\": \"unknown\"", "newText", "\"shard\": \"eu-central-7\""),
                                    Map.of("oldText", "\"errorCode\": \"NONE\"", "newText", "\"errorCode\": \"ERR_QUORUM_SPLIT_4821\""),
                                    Map.of("oldText", "\"retryMs\": 0", "newText", "\"retryMs\": 2750"))))));
            }
            default -> textReply("已从 " + discoveredLogPath.get() + " 定位根因：shard=eu-central-7, errorCode=ERR_QUORUM_SPLIT_4821, retryMs=2750。", new ModelClient.Usage(3600L, 90L, 2400L, 0L));
        });

        HarnessEnv env = new HarnessEnv(model, Map.of(101L, workspaceRoot), fakeExecutor, null);
        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), logCase.getInstruction());

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        verifyNoInteractions(env.messages);

        EvalGrader.GradingResult graded =
            EvalGrader.grade(
                logCase,
                new EvalGrader.GradingContext(
                    outcome.text(),
                    env.recordedTools,
                    Map.of(),
                    Map.of(),
                    repoDir,
                    baseSha,
                    EVALS_DIR,
                    logCase.getInitialState().getCodingRepo(),
                    null));
        assertThat(graded.verdict()).as("evidence=%s", graded.evidence()).isEqualTo(EvalReport.Verdict.PASS);
    }

    @Test
    void skillRereadAllowsMoreThanFiveSkillsAndReturnsUpdatedBodyAfterFolding() throws Exception {
        Map<Long, SkillEntity> skillStore = new ConcurrentHashMap<>();
        List<ContextSkill> catalog = new ArrayList<>();
        for (long i = 1; i <= 6; i++) {
            SkillEntity entity = new SkillEntity();
            entity.setId(i);
            entity.setName("release-skill-" + i);
            entity.setDescription("Release gate " + i);
            entity.setContent(
                i == 1
                    ? "SKILL-1-V1 " + "detail ".repeat(180)
                    : "RULE-" + i + "-OK " + "pad ".repeat(140));
            skillStore.put(i, entity);
            catalog.add(new ContextSkill(i, entity.getName(), entity.getDescription()));
        }

        // 小窗口 5000 Token 以便在第 7 轮前自然触发 >=80% 工具输出折叠，随后更新 skill 1 并重读
        AtomicInteger round = new AtomicInteger();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        ModelClient model = scriptedModel(5_000L, req -> {
            requests.add(req);
            int r = round.getAndIncrement();
            if (r < 6) {
                long skillId = r + 1L;
                return toolReplyWithUsage(
                    new ModelClient.Usage(r == 5 ? 4_200L : 1_200L, 30L, 800L, 0L),
                    new ModelMessage.ToolCall("s-" + skillId, "activate_skill", "{\"skillId\":\"" + skillId + "\"}"));
            }
            if (r == 6) {
                // 模拟外部修改 Skill 1 正文，再在历史出现折叠后重读 Skill 1
                skillStore.get(1L).setContent("SKILL-1-V2-UPDATED-BODY");
                return toolReplyWithUsage(
                    new ModelClient.Usage(4_200L, 30L, 800L, 0L),
                    new ModelMessage.ToolCall("s-extra", "activate_skill", "{\"skillId\":\"2\"}"));
            }
            if (r == 7) {
                // 此时第 1 轮的大输出已被 80% 折叠（保护最近 6 轮）
                boolean foldedEarlierSkill = req.messages().stream()
                    .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                    .map(ModelMessage.ToolResponseMessage.class::cast)
                    .flatMap(tr -> tr.responses().stream())
                    .anyMatch(tr -> tr.responseData().contains("[Earlier tool output folded:"));
                assertThat(foldedEarlierSkill).isTrue();
                return toolReplyWithUsage(
                    new ModelClient.Usage(3_000L, 30L, 1_000L, 0L),
                    new ModelMessage.ToolCall("s-reread", "activate_skill", "{\"skillId\":\"1\"}"));
            }
            assertThat(lastToolResponse(req)).isEqualTo("SKILL-1-V2-UPDATED-BODY");
            return textReply("6 个 Skill 全部读取成功，重读 Skill 1 得到 SKILL-1-V2-UPDATED-BODY。", new ModelClient.Usage(3_100L, 60L, 2_000L, 0L));
        });

        HarnessEnv env = new HarnessEnv(model, null, null, null);
        when(env.skills.publishedCatalog(env.actorId, env.projectId)).thenReturn(catalog);
        when(env.skills.activateSkill(anyLong(), anyLong(), anyLong()))
            .thenAnswer(inv -> skillStore.get(inv.getArgument(2, Long.class)));

        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), "读取全部 6 个项目 Skill，并在更新后重读 Skill 1。");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.text()).contains("SKILL-1-V2-UPDATED-BODY");
        verifyNoInteractions(env.messages);
        // 6 个不同 Skill + 1 次额外读取 + 1 次重读 = 8 次全部成功，无 5 个上限拦截
        assertThat(env.recordedTools)
            .hasSize(8)
            .allSatisfy(t -> assertThat(t.getState()).isEqualTo("ok"));
    }

    @Test
    void workspaceSwitchReturnsConciseRepoSummaryAndPreservesStablePromptPrefix(
        @TempDir Path tempDir) throws Exception {
        Path ws1Root = tempDir.resolve("ws-default");
        Path ws2Root = tempDir.resolve("ws-secondary");
        Files.createDirectories(ws1Root.resolve("tiny-ledger"));
        Files.createDirectories(ws2Root.resolve("secondary-app"));
        Files.writeString(
            ws2Root.resolve("secondary-app/service.txt"),
            "SECONDARY_RELEASE_TAG=REL-WS2-7749\nOWNER=team-aurora\n");

        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger round = new AtomicInteger();
        ModelClient model = scriptedModel(1_048_576L, req -> {
            requests.add(req);
            return switch (round.getAndIncrement()) {
                case 0 -> toolReply(new ModelMessage.ToolCall("w1", "list_workspaces", "{}"));
                case 1 -> toolReply(new ModelMessage.ToolCall("w2", "use_workspace", "{\"workspaceId\":\"202\"}"));
                case 2 -> {
                    assertThat(lastToolResponse(req))
                        .contains("Selected workspace 202")
                        .contains("secondary-app")
                        .contains("main")
                        .contains("abc1234");
                    yield toolReply(new ModelMessage.ToolCall("w3", "read_file", "{\"path\":\"secondary-app/service.txt\"}"));
                }
                default -> textReply("SECONDARY_RELEASE_TAG=REL-WS2-7749, OWNER=team-aurora", new ModelClient.Usage(2500L, 50L, 2000L, 0L));
            };
        });

        HarnessEnv env = new HarnessEnv(model, Map.of(101L, ws1Root, 202L, ws2Root), null, null);
        WorkspaceEntity ws1 = workspaceEntity(101L, env.projectId, env.topicId);
        WorkspaceEntity ws2 = workspaceEntity(202L, env.projectId, null);
        when(env.workspaces.findByTopic(env.projectId, env.topicId)).thenReturn(Optional.of(ws1));
        when(env.workspaces.list(env.projectId)).thenReturn(List.of(ws1, ws2));
        when(env.workspaces.require(env.projectId, 101L)).thenReturn(ws1);
        when(env.workspaces.require(env.projectId, 202L)).thenReturn(ws2);
        when(env.workspaceRepos.list(env.projectId, ws1))
            .thenReturn(List.of(new WorkspaceRepositoryService.RepositoryView("1", "tiny-ledger", "tiny-ledger", "main", "111222333444", "READY", false, false)));
        when(env.workspaceRepos.list(env.projectId, ws2))
            .thenReturn(List.of(new WorkspaceRepositoryService.RepositoryView("2", "secondary-app", "secondary-app", "main", "abc123456789", "READY", false, false)));

        EvalCase switchCase = loadCase("coding-workspace-switch");
        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), switchCase.getInstruction());

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        verifyNoInteractions(env.messages);

        // #66: 切换工作区只能追加工具结果，绝不改写先前消息前缀（保持 Prompt Cache 前缀稳定）
        assertThat(requests).hasSize(4);
        String system0 = messageText(requests.get(0).messages().get(0));
        String user0 = messageText(requests.get(0).messages().get(1));
        assertThat(user0).contains("<environment>").contains("tiny-ledger");
        for (int i = 1; i < requests.size(); i++) {
            assertThat(messageText(requests.get(i).messages().get(0))).isEqualTo(system0);
            assertThat(messageText(requests.get(i).messages().get(1))).isEqualTo(user0);
        }

        EvalGrader.GradingResult graded =
            EvalGrader.grade(
                switchCase,
                new EvalGrader.GradingContext(
                    outcome.text(),
                    env.recordedTools,
                    Map.of(),
                    Map.of(),
                    null,
                    null,
                    EVALS_DIR,
                    null,
                    null));
        assertThat(graded.verdict()).isEqualTo(EvalReport.Verdict.PASS);
    }

    @Test
    void postCompactionContinuationAndEvalComparisonReportMetricsAndFailureCategories(
        @TempDir Path tempDir) throws Exception {
        Path workspaceRoot = tempDir.resolve("ws-compact");
        Files.createDirectories(workspaceRoot);
        Files.writeString(workspaceRoot.resolve("notes.txt"), "FINAL-KEY=COMPACT-OK-991");

        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger callIdx = new AtomicInteger();
        // contextWindow=10_000 -> 第 7 轮后报 promptTokens=9_500 (>=90%)，触发压缩摘要后继续执行工具并完成任务
        ModelClient model = scriptedModel(10_000L, req -> {
            requests.add(req);
            int idx = callIdx.getAndIncrement();
            if (idx < 7) {
                long promptTok = idx == 6 ? 9_500L : 2_000L;
                return toolReplyWithUsage(
                    new ModelClient.Usage(promptTok, 40L, 1_500L, 0L),
                    new ModelMessage.ToolCall("r-" + idx, "read_file", "{\"path\":\"notes.txt\"}"));
            }
            if (idx == 7) {
                // 压缩摘要请求：无工具，使用当前模型总结旧历史
                assertThat(req.tools()).isEmpty();
                return textReply(
                    "## Goal\nRead notes.txt and report FINAL-KEY.\n## Remaining Work\nVerify and deliver final answer.",
                    new ModelClient.Usage(400L, 80L, 100L, 0L));
            }
            if (idx == 8) {
                // 压缩后继续执行：仍能正常调用工具并保留系统/初始任务 + 摘要消息
                assertThat(messageText(req.messages().get(0))).isEqualTo(messageText(requests.get(0).messages().get(0)));
                assertThat(messageText(req.messages().get(1))).isEqualTo(messageText(requests.get(0).messages().get(1)));
                assertThat(messageText(req.messages().get(2)))
                    .contains("<compacted_history>")
                    .contains("Summary of earlier rounds in this run");
                return toolReplyWithUsage(
                    new ModelClient.Usage(1_800L, 35L, 1_200L, 0L),
                    new ModelMessage.ToolCall("r-post", "read_file", "{\"path\":\"notes.txt\"}"));
            }
            return textReply("压缩后继续执行确认：FINAL-KEY=COMPACT-OK-991。", new ModelClient.Usage(1_900L, 45L, 1_600L, 0L));
        });

        HarnessEnv env = new HarnessEnv(model, Map.of(101L, workspaceRoot), null, null);
        AgentChatService.Outcome outcome =
            env.service.runTask(env.evalTask(false), "持续核对 notes.txt 并在压缩后继续输出 FINAL-KEY。");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.text()).contains("COMPACT-OK-991");
        assertThat(requests).hasSize(10);
        verifyNoInteractions(env.messages);

        // 校验 EvalComparison & EvalReportRenderer 报告：通过率、隐藏验收、越界改动、工具调用次数、输入 Token、缓存命中率，
        // 以及业务失败（FAIL）vs 超时（TIMEOUT）vs 评测环境故障（ERROR）严格分离
        EvalReport.BatchMeta baseMeta =
            new EvalReport.BatchMeta(
                "batch-before", "before-spec64", "baseline ee6fcae", "ee6fcae", false,
                "prompt-v1", "tools-v1", "deepseek-flash", "deepseek-flash", "https://api.deepseek.com",
                "USD", Map.of("maxRounds", "30", "maxTokens", "4096"));
        EvalReport.BatchMeta currMeta =
            new EvalReport.BatchMeta(
                "batch-after", "after-spec64", "spec64 b2762a2", "b2762a2", false,
                "prompt-spec64", "tools-spec64", "deepseek-flash", "deepseek-flash", "https://api.deepseek.com",
                "USD", Map.of("maxRounds", "100", "maxTokens", "65536", "contextWindow", "1048576"));

        List<EvalReport.AttemptReport> baseAttempts = List.of(
            sampleAttempt("batch-before", "coding-debug-misleading-symptom", "v1", EvalReport.Verdict.FAIL, "SCOPE_EXCEEDED", 3, 4, 12, 50_000L, 20_000L),
            sampleAttempt("batch-before", "memory-recall-recent", "v1", EvalReport.Verdict.TIMEOUT, "TIMEOUT", 0, 2, 1, 8_000L, 2_000L),
            sampleAttempt("batch-before", "coding-discount-rounding", "v1", EvalReport.Verdict.ERROR, "ENVIRONMENT_ERROR", 0, 0, 0, null, null));
        List<EvalReport.AttemptReport> currAttempts = List.of(
            sampleAttempt("batch-after", "coding-debug-misleading-symptom", "v1", EvalReport.Verdict.PASS, null, 4, 4, 6, 22_000L, 15_400L),
            sampleAttempt("batch-after", "memory-recall-recent", "v1", EvalReport.Verdict.PASS, null, 2, 2, 0, 2_400L, 1_800L),
            sampleAttempt("batch-after", "coding-discount-rounding", "v1", EvalReport.Verdict.PASS, null, 4, 4, 3, 9_000L, 6_300L),
            sampleAttempt("batch-after", "coding-long-log-search", "v1", EvalReport.Verdict.PASS, null, 3, 3, 3, 11_000L, 7_700L));

        EvalComparison.ComparisonReport cmp =
            EvalComparison.compare(
                new EvalComparison.BatchSnapshot(currMeta, currAttempts),
                new EvalComparison.BatchSnapshot(baseMeta, baseAttempts),
                "EXPLICIT",
                "Spec #64 固定基线前后对比");
        EvalReport.SuiteReport suite = EvalReportSummary.summarize(currMeta, currAttempts, cmp);
        String md = EvalReportRenderer.renderMarkdown(suite, null);

        // 业务失败 (FAIL) 与 TIMEOUT 计入有效样本，ERROR 独立隔离在 baselineErrors 中；新增用例进入 addedCases
        assertThat(cmp.commonCaseCount()).isEqualTo(3);
        assertThat(cmp.addedCases()).containsExactly("coding-long-log-search");
        assertThat(cmp.baselineErrors()).singleElement()
            .satisfies(e -> assertThat(e.failureCategory()).isEqualTo("ENVIRONMENT_ERROR"));
        assertThat(cmp.passRatePp().baseline()).isCloseTo(0.0, offset(0.01));
        assertThat(cmp.passRatePp().current()).isCloseTo(100.0, offset(0.01));
        assertThat(cmp.avgToolCalls().delta()).isNegative();
        assertThat(cmp.avgPromptTokens().delta()).isNegative();
        assertThat(cmp.cacheHitRatePp().delta()).isPositive();
        assertThat(cmp.configDiffs())
            .extracting(EvalComparison.ConfigDiff::field)
            .contains("codeVersion", "config.maxRounds", "config.maxTokens", "config.contextWindow");
        assertThat(md)
            .contains("Avg Tool Calls")
            .contains("Cache Hit Rate (%)")
            .contains("Tool Usage Diffs")
            .contains("Added**: `coding-long-log-search`");
    }

    private final class HarnessEnv {
        final Long actorId = TestIds.next();
        final Long projectId = TestIds.next();
        final Long topicId = TestIds.next();
        final Long agentId = TestIds.next();
        final MessageService messages = mock(MessageService.class);
        final TopicService topics = mock(TopicService.class);
        final ChatHistoryService history = mock(ChatHistoryService.class);
        final SkillService skills = mock(SkillService.class);
        final WorkspaceService workspaces = mock(WorkspaceService.class);
        final WorkspaceRepositoryService workspaceRepos = mock(WorkspaceRepositoryService.class);
        final SandboxSessionManager sessions = mock(SandboxSessionManager.class);
        final List<AgentRunToolEntity> recordedTools = new CopyOnWriteArrayList<>();
        final AgentChatService service;

        HarnessEnv(
            ModelClient model,
            Map<Long, Path> workspaceRoots,
            CommandExecutor commandExecutor,
            String customProjectMemory) {
            TopicEntity topic = new TopicEntity();
            topic.setId(topicId);
            topic.setProjectId(projectId);
            topic.setName("Eval Topic");
            when(topics.requireTopic(projectId, topicId, actorId)).thenReturn(topic);
            when(history.recentMessages(anyLong(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
            when(skills.publishedCatalog(anyLong(), anyLong())).thenReturn(List.of());

            ProjectMemoryService projectMemory = mock(ProjectMemoryService.class);
            when(projectMemory.get(anyLong(), anyLong()))
                .thenReturn(new ProjectMemoryResponse("1", customProjectMemory == null ? "" : customProjectMemory, LocalDateTime.now()));
            TopicMemoryService topicMemory = mock(TopicMemoryService.class);
            when(topicMemory.read(anyLong(), anyLong()))
                .thenReturn(new TopicMemoryResponse("1", "2", "", null));
            AgentMemoryService agentMemory = mock(AgentMemoryService.class);
            when(agentMemory.view(anyLong(), anyLong())).thenReturn("");

            WorkspacePathResolver pathResolver = mock(WorkspacePathResolver.class);
            Map<Long, Path> roots = workspaceRoots == null ? Map.of() : workspaceRoots;
            Map<Long, WorkspaceEntity> workspaceEntities = new HashMap<>();
            WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
            if (!roots.isEmpty()) {
                Long conversationWsId = roots.keySet().stream().sorted(Comparator.naturalOrder()).findFirst().orElseThrow();
                WorkspaceEntity conversationWs = workspaceEntity(conversationWsId, projectId, topicId);
                for (Long id : roots.keySet()) {
                    workspaceEntities.put(
                        id,
                        workspaceEntity(id, projectId, id.equals(conversationWsId) ? topicId : null));
                }
                when(workspaceMapper.selectById(anyLong()))
                    .thenAnswer(inv -> workspaceEntities.get(inv.getArgument(0, Long.class)));
                when(workspaces.findByTopic(projectId, topicId)).thenReturn(Optional.of(conversationWs));
                when(workspaces.ensureForTopic(projectId, topicId)).thenReturn(conversationWs);
                when(workspaces.list(projectId)).thenReturn(List.of(conversationWs));
                when(workspaces.require(projectId, conversationWsId)).thenReturn(conversationWs);
                when(sessions.require(anyLong()))
                    .thenAnswer(inv -> {
                        Long wsId = inv.getArgument(0);
                        return new SandboxSession(1L, wsId, UUID.nameUUIDFromBytes(("sb-" + wsId).getBytes(StandardCharsets.UTF_8)), "key-" + wsId);
                    });
                when(sessions.acquire(anyLong(), anyLong(), anyLong()))
                    .thenAnswer(inv -> {
                        Long runId = inv.getArgument(0);
                        Long wsId = inv.getArgument(2);
                        return new SandboxSession(runId, wsId, UUID.nameUUIDFromBytes(("sb-" + wsId).getBytes(StandardCharsets.UTF_8)), "key-" + wsId);
                    });
                when(pathResolver.resolveLocal(any()))
                    .thenAnswer(
                        inv ->
                            roots.get(
                                Long.parseLong(
                                    inv.<String>getArgument(0)
                                        .substring(inv.<String>getArgument(0).lastIndexOf('/') + 1))));
                when(pathResolver.resolveLocalPath(any()))
                    .thenAnswer(
                        inv ->
                            roots.get(
                                Long.parseLong(
                                    inv.<String>getArgument(0)
                                        .substring(inv.<String>getArgument(0).lastIndexOf('/') + 1))));
            }

            RepositoryFileResolver fileResolver = new RepositoryFileResolver();
            SandboxProperties props = new SandboxProperties();
            SandboxFiles sandboxFiles =
                new SandboxFiles(
                    pathResolver,
                    workspaceMapper,
                    new FileReadTool(fileResolver),
                    new FileWriteTool(fileResolver, props),
                    new FileEditTool(fileResolver, props),
                    new FileSearchTool(fileResolver));

            SandboxCommands sandboxCommands;
            if (commandExecutor != null) {
                CommandRunTool runTool = new CommandRunTool(commandExecutor);
                CommandExecutionService execService = mock(CommandExecutionService.class);
                AtomicLong execSeq = new AtomicLong(500L);
                Map<Long, CommandExecution> execStore = new ConcurrentHashMap<>();
                when(execService.start(any(), any(), any(), anyLong(), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        long execId = execSeq.incrementAndGet();
                        Long wsId = inv.getArgument(3);
                        String dir = inv.getArgument(4);
                        @SuppressWarnings("unchecked")
                        List<String> cmd = inv.getArgument(5);
                        Duration timeout = inv.getArgument(6);
                        @SuppressWarnings("unchecked")
                        Map<String, String> envMap = inv.getArgument(7);
                        UUID sbId = UUID.nameUUIDFromBytes(("sb-" + wsId).getBytes(StandardCharsets.UTF_8));
                        Instant now = Instant.now();
                        CommandRunTool.Outcome out =
                            runTool.run(
                                new SandboxAllocation(
                                    sbId, 1L, "key-" + wsId, "dev-tools", "READY", "FAKE",
                                    now, now, now.plusSeconds(300), now.plusSeconds(600), timeout, "cid-" + wsId),
                                roots.get(wsId),
                                dir,
                                cmd,
                                timeout,
                                envMap,
                                execId);
                        CommandExecution ce =
                            new CommandExecution(
                                execId,
                                sbId,
                                "command.run",
                                ExecutionStatus.SUCCEEDED,
                                out.exitCode(),
                                out.toMap(),
                                null,
                                null);
                        execStore.put(execId, ce);
                        return ce;
                    });
                when(execService.await(anyLong(), any()))
                    .thenAnswer(inv -> execStore.get(inv.getArgument(0, Long.class)));
                sandboxCommands = new SandboxCommands(sessions, execService);
            } else {
                sandboxCommands = mock(SandboxCommands.class);
            }

            AgentRunService runs = mock(AgentRunService.class);
            AtomicLong runIds = new AtomicLong(1000L);
            when(runs.startRoot(any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    AgentRunEntity run = new AgentRunEntity();
                    run.setId(runIds.incrementAndGet());
                    run.setAgentId(inv.getArgument(0));
                    run.setProjectId(inv.getArgument(1));
                    run.setTopicId(inv.getArgument(2));
                    run.setStatus(RunStatus.RUNNING);
                    return run;
                });
            doAnswer(inv -> {
                AgentRunEntity run = inv.getArgument(0);
                run.setStatus(inv.getArgument(1, RunStatus.class));
                run.setResult(inv.getArgument(2));
                run.setRounds(inv.getArgument(3));
                return null;
            }).when(runs).finishRoot(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());

            AgentStreamService streams = mock(AgentStreamService.class);
            when(streams.sink(any())).thenAnswer(inv -> {
                AgentRunEntity run = inv.getArgument(0);
                Map<String, AgentRunToolEntity> pending = new ConcurrentHashMap<>();
                return new RunStreamSink() {
                    @Override public void roundStarted() {}
                    @Override public void delta(String text) {}
                    @Override
                    public void toolStarted(String toolCallId, String toolName, String input) {
                        AgentRunToolEntity row = new AgentRunToolEntity();
                        row.setRunId(run.getId());
                        row.setToolCallId(toolCallId);
                        row.setTool(toolName);
                        row.setInput(input);
                        row.setStartedAt(LocalDateTime.now(ZoneOffset.UTC));
                        pending.put(toolCallId, row);
                    }
                    @Override
                    public void toolFinished(String toolCallId, String toolName, String state, String errorCode, String output) {
                        AgentRunToolEntity row = pending.getOrDefault(toolCallId, new AgentRunToolEntity());
                        row.setRunId(run.getId());
                        row.setToolCallId(toolCallId);
                        row.setTool(toolName);
                        row.setState(state);
                        row.setOutput(output);
                        row.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
                        recordedTools.add(row);
                    }
                    @Override public void finished() {}
                };
            });

            AgentEntity agent = new AgentEntity();
            agent.setId(agentId);
            agent.setProjectId(projectId);
            agent.setName("EvalAgent");
            agent.setDescription("Automated eval agent");
            agent.setStatus(AgentEntity.STATUS_ACTIVE);
            AgentService agentService = mock(AgentService.class);
            when(agentService.requireActiveProjectAgent(projectId, agentId)).thenReturn(agent);
            ProjectAccessService access = mock(ProjectAccessService.class);
            when(access.isProjectAdmin(projectId, actorId)).thenReturn(true);

            BriefingService briefing =
                new BriefingService(
                    topics,
                    history,
                    skills,
                    projectMemory,
                    topicMemory,
                    agentMemory,
                    TestPlans.empty(),
                    workspaces,
                    workspaceRepos,
                    Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC));
            AgentLoop loop = new AgentLoop(model, JSON, 100, 4, Duration.ofSeconds(30));
            this.service =
                new AgentChatService(
                    new GitHubCapability(sandboxCommands, mock(GitHubRepositoryService.class)),
                    sandboxCommands,
                    workspaces,
                    workspaceRepos,
                    loop,
                    JSON,
                    briefing,
                    skills,
                    history,
                    messages,
                    runs,
                    streams,
                    sessions,
                    sandboxFiles,
                    mock(AttachmentService.class),
                    projectMemory,
                    topicMemory,
                    agentMemory,
                    agentService,
                    mock(AgentApplicationService.class),
                    access,
                    mock(McpToolCallbacks.class),
                    childExecutor,
                    4,
                    HarnessMetrics.noop(),
                    TestPlans.empty());
        }

        AgentChatService.TaskRun evalTask(boolean direct) {
            return AgentChatService.TaskRun.forTask(agentId, projectId, topicId, actorId, direct);
        }
    }

    @FunctionalInterface
    private interface ScriptedStep {
        ModelClient.Reply apply(ModelClient.Request request) throws Exception;
    }

    private static ModelClient scriptedModel(long contextWindow, ScriptedStep handler) {
        ModelClient model = mock(ModelClient.class);
        when(model.modelName()).thenReturn("deepseek-flash-controlled");
        when(model.baseUrl()).thenReturn("https://controlled.local");
        when(model.contextWindow()).thenReturn(contextWindow);
        when(model.stream(any(), any()))
            .thenAnswer(inv -> {
                ModelClient.Request req = inv.getArgument(0);
                try {
                    return Mono.just(handler.apply(req));
                } catch (Exception e) {
                    return Mono.error(e);
                }
            });
        return model;
    }

    private static ModelClient.Reply textReply(String text, ModelClient.Usage usage) {
        return new ModelClient.Reply(new ModelMessage.AssistantMessage(text, List.of(), null), "stop", usage);
    }

    private static ModelClient.Reply toolReply(ModelMessage.ToolCall... calls) {
        return toolReplyWithUsage(new ModelClient.Usage(1_200L, 40L, 800L, 0L), calls);
    }

    private static ModelClient.Reply toolReplyWithUsage(
        ModelClient.Usage usage, ModelMessage.ToolCall... calls) {
        return new ModelClient.Reply(new ModelMessage.AssistantMessage("", List.of(calls), null), "tool_calls", usage);
    }

    private static EvalCase loadCase(String id) throws IOException {
        return EvalCase.loadAll(EVALS_DIR.resolve("cases"), JSON).stream()
            .filter(c -> id.equals(c.getId()))
            .findFirst()
            .orElseThrow();
    }

    private static WorkspaceEntity workspaceEntity(Long id, Long projectId, Long topicId) {
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(id);
        ws.setProjectId(projectId);
        ws.setTopicId(topicId);
        return ws;
    }

    private static String lastToolResponse(ModelClient.Request req) {
        for (int i = req.messages().size() - 1; i >= 0; i--) {
            if (req.messages().get(i) instanceof ModelMessage.ToolResponseMessage tr && !tr.responses().isEmpty()) {
                return tr.responses().getLast().responseData();
            }
        }
        return "";
    }

    private static String extractContainerLogPath(String text) {
        for (String token : text.split("[\\s,;()\"']+")) {
            if (token.startsWith("/tmp/qgents-cmd-")) {
                return token.replaceAll("[.]$", "");
            }
        }
        throw new AssertionError("No /tmp/qgents-cmd- path found in: " + text);
    }

    private static String messageText(ModelMessage msg) {
        return switch (msg) {
            case ModelMessage.SystemMessage s -> s.text();
            case ModelMessage.UserMessage u -> u.text();
            case ModelMessage.AssistantMessage a -> a.text();
            case ModelMessage.ToolResponseMessage t ->
                t.responses().isEmpty() ? "" : t.responses().getLast().responseData();
        };
    }

    private static EvalReport.AttemptReport sampleAttempt(
        String batchId,
        String caseId,
        String version,
        EvalReport.Verdict verdict,
        String failureCategory,
        int cPass,
        int cTotal,
        int toolCalls,
        Long promptTokens,
        Long cachedTokens) {
        Double cacheRate =
            promptTokens != null && promptTokens > 0 && cachedTokens != null
                ? (double) cachedTokens / promptTokens
                : null;
        List<EvalToolStats.ToolStat> toolStats =
            toolCalls == 0
                ? List.of()
                : List.of(new EvalToolStats.ToolStat("edit_file", toolCalls, toolCalls, 0, 0, 1.0, 100L * toolCalls, 100.0, toolCalls));
        return new EvalReport.AttemptReport(
            batchId,
            batchId,
            caseId,
            version,
            caseId.startsWith("coding-") ? "coding" : "memory",
            1,
            1L,
            List.of(1L),
            verdict == EvalReport.Verdict.ERROR ? "ERROR" : (verdict == EvalReport.Verdict.TIMEOUT ? "CANCELLED" : "SUCCEEDED"),
            verdict,
            failureCategory,
            failureCategory,
            "deepseek-flash",
            "https://api.deepseek.com",
            "sha",
            "p",
            "t",
            1000L,
            200L,
            700L,
            100L,
            verdict == EvalReport.Verdict.ERROR ? null : Math.max(1, toolCalls),
            toolCalls,
            toolCalls,
            0,
            0,
            toolCalls == 0 ? null : 1.0,
            toolStats,
            promptTokens,
            cachedTokens,
            cacheRate,
            promptTokens == null ? null : 200L,
            promptTokens == null ? null : 0L,
            null,
            "USD",
            "done",
            cPass,
            Math.max(0, cTotal - cPass),
            0,
            cTotal,
            cTotal == 0 ? null : (double) cPass / cTotal,
            List.of(),
            List.of(),
            List.of(),
            batchId + "/" + caseId + "/attempt-1.json");
    }
}
