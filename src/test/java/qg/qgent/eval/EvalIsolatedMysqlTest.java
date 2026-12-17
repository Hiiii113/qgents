package qg.qgent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mysql.cj.jdbc.MysqlDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentService;
import qg.qgent.chat.dto.TopicResponse;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.service.TopicService;
import qg.qgent.eval.entity.EvalAttemptEntity;
import qg.qgent.eval.entity.EvalBatchEntity;
import qg.qgent.eval.entity.EvalCaseEntity;
import qg.qgent.eval.mapper.EvalAttemptMapper;
import qg.qgent.eval.mapper.EvalBatchMapper;
import qg.qgent.eval.mapper.EvalCaseMapper;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.runtime.AgentChatService;
import qg.qgent.harness.runtime.AgentLoop;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.project.dto.ProjectResponse;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.team.dto.TeamResponse;
import qg.qgent.team.mapper.TeamMemberMapper;
import qg.qgent.team.service.TeamService;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * 隔离 MySQL 端到端行为验证（#60）：
 * 在全新临时独立评测库执行真实 qgents_schema.sql + eval_schema.sql、真实 MyBatis-Plus Mapper、
 * 真实 EvalRunner / EvalStore / EvalGrader / 隐藏测试与可控模型，验证单行自足结果、
 * 月报根因 1->3 验收点改善、多轮/子 Agent 去重/重复尝试/越界/超时/无工具/缺失用量/环境异常及两批对比，
 * 并确认日常库 qgents 绝不被触碰。
 */
class EvalIsolatedMysqlTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path EVALS_DIR = Path.of("evals");

    private static String adminHost;
    private static int adminPort;
    private static String adminUser;
    private static String adminPassword;
    private static String testDbName;
    private static String testJdbcUrl;
    private static SqlSessionFactory sqlSessionFactory;
    private static SqlSession sharedSession;
    private static EvalStore evalStore;
    private static AgentRunMapper agentRunMapper;
    private static AgentRunToolMapper agentRunToolMapper;

    @BeforeAll
    static void setUpIsolatedDatabase() throws Exception {
        adminPassword = System.getenv("EVAL_TEST_MYSQL_PASSWORD");
        if (adminPassword == null || adminPassword.isBlank()) {
            adminPassword = System.getenv("MYSQL_ROOT_PASSWORD");
        }
        Assumptions.assumeTrue(
            adminPassword != null && !adminPassword.isBlank(),
            "跳过隔离 MySQL 集成测试：未配置 EVAL_TEST_MYSQL_PASSWORD / MYSQL_ROOT_PASSWORD");

        adminHost = envOrDefault("EVAL_TEST_MYSQL_HOST", "127.0.0.1");
        adminPort = Integer.parseInt(envOrDefault("EVAL_TEST_MYSQL_PORT", "13306"));
        adminUser = envOrDefault("EVAL_TEST_MYSQL_USER", "root");
        testDbName = "qgents_eval_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        testJdbcUrl =
            "jdbc:mysql://"
                + adminHost
                + ":"
                + adminPort
                + "/"
                + testDbName
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowMultiQueries=true";

        EvalDatabaseGuard.requireIsolatedEvalDatabase(testJdbcUrl, EvalDatabaseGuard.DEFAULT_DAILY_DB_NAME);

        String serverUrl =
            "jdbc:mysql://"
                + adminHost
                + ":"
                + adminPort
                + "/?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowMultiQueries=true";
        try (Connection conn = DriverManager.getConnection(serverUrl, adminUser, adminPassword);
                Statement st = conn.createStatement()) {
            st.execute("CREATE DATABASE `" + testDbName + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }

        try (Connection conn = DriverManager.getConnection(testJdbcUrl, adminUser, adminPassword)) {
            executeSqlFile(conn, Path.of("src/main/resources/db/qgents_schema.sql"));
            executeSqlFile(conn, Path.of("src/main/resources/db/eval_schema.sql"));
        }

        MysqlDataSource ds = new MysqlDataSource();
        ds.setURL(testJdbcUrl);
        ds.setUser(adminUser);
        ds.setPassword(adminPassword);

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.setEnvironment(new Environment("eval-test", new JdbcTransactionFactory(), ds));
        List<Class<?>> mappers =
            List.of(
                EvalCaseMapper.class,
                EvalBatchMapper.class,
                EvalAttemptMapper.class,
                AgentRunMapper.class,
                AgentRunToolMapper.class);
        for (Class<?> mapper : mappers) {
            cfg.addMapper(mapper);
        }
        for (Class<?> mapper : mappers) {
            loadMapperXmlIfPresent(cfg, mapper);
        }
        sqlSessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        sharedSession = sqlSessionFactory.openSession(true);

        evalStore =
            new EvalStore(
                sharedSession.getMapper(EvalCaseMapper.class),
                sharedSession.getMapper(EvalBatchMapper.class),
                sharedSession.getMapper(EvalAttemptMapper.class));
        agentRunMapper = sharedSession.getMapper(AgentRunMapper.class);
        agentRunToolMapper = sharedSession.getMapper(AgentRunToolMapper.class);
    }

    @AfterAll
    static void tearDownIsolatedDatabase() throws Exception {
        if (sharedSession != null) {
            sharedSession.close();
        }
        if (testDbName != null && adminPassword != null && !adminPassword.isBlank()) {
            String serverUrl =
                "jdbc:mysql://" + adminHost + ":" + adminPort + "/?serverTimezone=UTC";
            try (Connection conn = DriverManager.getConnection(serverUrl, adminUser, adminPassword);
                    Statement st = conn.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + testDbName + "`");
            }
        }
    }

    @Test
    void rejectsDailyDatabaseBeforeTouchingItAndNeverCreatesEvalTablesInDailyDb() throws Exception {
        String dailyUrl =
            "jdbc:mysql://" + adminHost + ":" + adminPort + "/qgents?serverTimezone=UTC";
        assertThatThrownBy(() -> EvalMain.execute(new String[] {"--db-url", dailyUrl}))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("禁止将评测数据写入日常库");

        // 确认日常库 qgents 不含任何 eval_* 表
        try (Connection conn = DriverManager.getConnection(dailyUrl, adminUser, adminPassword);
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SHOW TABLES LIKE 'eval_%'")) {
            assertThat(rs.next()).as("日常库不应存在 eval_* 表").isFalse();
        }
    }

    @Test
    void runsMonthlyReportTwoBatchesAndDetectsCriteriaImprovementWithSelfContainedRow(
        @TempDir Path tempDir) throws Exception {
        Path wsRoot = tempDir.resolve("workspaces");
        AtomicReference<Path> currentWorkspace = new AtomicReference<>();
        AtomicReference<String> fixMode = new AtomicReference<>("FIX_ONE");
        AtomicInteger runSeq = new AtomicInteger(0);

        EvalRunner runner =
            createRunner(
                wsRoot,
                "deepseek-chat",
                "https://api.deepseek.com?api_key=should-not-leak",
                (task, instruction) -> {
                    Path repoDir = currentWorkspace.get().resolve("order-ledger");
                    applyMonthlyReportPartialFix(repoDir, fixMode.get());
                    long runId = insertRun(task, null, RunStatus.SUCCEEDED, "partial fix");
                    insertTool(runId, "c1", "read_file", "ok", 50L);
                    insertTool(runId, "c2", "edit_file", "ok", 120L);
                    return new AgentChatService.Outcome(
                        runId,
                        RunStatus.SUCCEEDED,
                        "applied " + fixMode.get(),
                        3,
                        new AgentLoop.Metrics(1000L, 400L, 600L, 50L, 210L, 800L, 170L, 2, 0));
                },
                currentWorkspace);

        // Batch 1：修复 1/4 隐藏验收点（缓存键与月份隔离），整题仍失败；首次运行无基线
        EvalReport.SuiteReport batch1 =
            runner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out"),
                    "coding",
                    "coding-debug-misleading-symptom",
                    1,
                    180,
                    "deepseek-chat",
                    null,
                    null,
                    false,
                    "monthly-exp-1",
                    "fix cache only",
                    "abc111",
                    false,
                    "prompt-v1",
                    "tools-v1",
                    Map.of("maxRounds", 30, "temperature", 0.2, "apiKey", "secret-must-strip"),
                    null));

        assertThat(batch1.errored()).isZero();
        assertThat(batch1.passed()).isZero();
        assertThat(batch1.validAttempts()).isEqualTo(1);
        assertThat(batch1.comparison().hasBaseline()).isFalse();

        // 抽取数据库单行即可复核完整一次尝试（无需关联其他表）
        EvalAttemptEntity row1 =
            evalStore.findAttempt(batch1.batchId(), "coding-debug-misleading-symptom", 1);
        assertThat(row1).isNotNull();
        assertThat(row1.getExperimentName()).isEqualTo("monthly-exp-1");
        assertThat(row1.getCaseVersion()).hasSize(64);
        assertThat(row1.getModel()).isEqualTo("deepseek-chat");
        assertThat(row1.getCodeVersion()).isEqualTo("abc111");
        assertThat(row1.getPromptVersion()).isEqualTo("prompt-v1");
        assertThat(row1.getToolVersion()).isEqualTo("tools-v1");
        assertThat(row1.getVerdict()).isEqualTo("FAIL");
        assertThat(row1.getFailureCategory()).isEqualTo("HIDDEN_TEST_FAILED");
        assertThat(row1.getCriteriaTotal()).isEqualTo(7);
        assertThat(row1.getCriteriaPassed()).isEqualTo(4); // diff + allowed + smoke + 1 hidden
        assertThat(row1.getTtftMs()).isEqualTo(210L);
        assertThat(row1.getPromptTokens()).isEqualTo(1000L);
        assertThat(row1.getReasoningTokens()).isEqualTo(50L);
        assertThat(row1.getToolCalls()).isEqualTo(2);
        assertThat(row1.getToolSucceeded()).isEqualTo(2);
        assertThat(row1.getToolSuccessRate().doubleValue()).isCloseTo(1.0, offset(1e-6));
        assertThat(row1.getEstimatedCost().doubleValue()).isPositive();
        assertThat(Path.of(row1.getEvidencePath())).exists();

        // 批次表中不保存任何凭证
        EvalBatchEntity batchRow1 = evalStore.findBatch(batch1.batchId());
        assertThat(batchRow1.getBaseUrl()).doesNotContain("should-not-leak");
        assertThat(batchRow1.getConfigJson()).doesNotContain("secret-must-strip");

        EvalCaseEntity caseRow =
            evalStore.findCase("coding-debug-misleading-symptom", row1.getCaseVersion());
        assertThat(caseRow).isNotNull();
        assertThat(caseRow.getFixtureDigest()).hasSize(64);
        assertThat(caseRow.getHiddenTestDigest()).hasSize(64);

        // Batch 2：再修汇率边界 -> 通过 3/4 隐藏验收点（repeat=2 观察不同重复次数），整题仍失败，自动对比 Batch 1
        fixMode.set("FIX_THREE");
        EvalReport.SuiteReport batch2 =
            runner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out"),
                    "coding",
                    "coding-debug-misleading-symptom",
                    2,
                    180,
                    "deepseek-chat",
                    null,
                    null,
                    false,
                    "monthly-exp-2",
                    "also fix rate boundary",
                    "abc222",
                    false,
                    "prompt-v2",
                    "tools-v1",
                    Map.of("maxRounds", 30, "temperature", 0.2),
                    null));

        assertThat(batch2.totalAttempts()).isEqualTo(2);
        assertThat(batch2.passed()).isZero();
        assertThat(batch2.comparison().hasBaseline()).isTrue();
        assertThat(batch2.comparison().selectionMode()).isEqualTo("AUTO");
        assertThat(batch2.comparison().baselineBatchId()).isEqualTo(batch1.batchId());
        assertThat(batch2.comparison().passRatePp().delta()).isCloseTo(0.0, offset(0.01));
        assertThat(batch2.comparison().criteriaPassRatePp().delta()).isGreaterThan(20.0);
        assertThat(batch2.comparison().improvedCases())
            .singleElement()
            .satisfies(c -> {
                assertThat(c.caseId()).isEqualTo("coding-debug-misleading-symptom");
                assertThat(c.baselineValidAttempts()).isEqualTo(1);
                assertThat(c.currentValidAttempts()).isEqualTo(2);
                assertThat(c.improvedCriteria())
                    .extracting(EvalComparison.CriterionTransition::criterionId)
                    .containsExactlyInAnyOrder(
                        "coding.hidden.rate_effective_on_boundary",
                        "coding.hidden.rate_without_earlier_version");
            });

        // 两次尝试各自落库一行
        assertThat(evalStore.findAttempt(batch2.batchId(), "coding-debug-misleading-symptom", 1))
            .isNotNull();
        assertThat(evalStore.findAttempt(batch2.batchId(), "coding-debug-misleading-symptom", 2))
            .isNotNull();
        String md2 = Files.readString(tempDir.resolve("out").resolve(batch2.batchId()).resolve("report.md"));
        assertThat(md2)
            .contains("monthly-exp-2")
            .contains("Improved Cases")
            .contains("coding.hidden.rate_effective_on_boundary");
    }

    @Test
    void coversMultiTurnSubagentDeduplicationScopeTimeoutMissingUsageAndErrors(
        @TempDir Path tempDir) throws Exception {
        Path wsRoot = tempDir.resolve("ws-edge");
        AtomicReference<Path> currentWorkspace = new AtomicReference<>();

        // 1. 多轮 + 子 Agent 工具去重 + 首 Token 延迟取首次有效观测
        AtomicInteger turnIdx = new AtomicInteger(0);
        EvalRunner multiTurnRunner =
            createRunner(
                wsRoot,
                "unpriced-model",
                "https://api.example.com",
                (task, instruction) -> {
                    int turn = turnIdx.incrementAndGet();
                    long rootId = insertRun(task, null, RunStatus.SUCCEEDED, "turn-" + turn);
                    if (turn == 1) {
                        // 第 1 轮无首字延迟，派生子 Agent 调用 1 次 ok 工具 + 1 次中性工具（无结束时间）
                        long childId = insertRun(task, rootId, RunStatus.SUCCEEDED, "subagent");
                        insertTool(childId, "sub-1", "read_memory", "ok", 90L);
                        insertTool(childId, "sub-2", "search_chat_history", "done", null);
                        return new AgentChatService.Outcome(
                            rootId,
                            RunStatus.SUCCEEDED,
                            "已记住",
                            1,
                            new AgentLoop.Metrics(400L, 100L, 0L, 0L, null, 300L, 90L, 2, 0));
                    }
                    if (turn == 2) {
                        // 第 2 轮首次观测到 TTFT=180ms，且有 1 次失败工具
                        insertTool(rootId, "root-2", "edit_memory", "failed", 40L);
                        return new AgentChatService.Outcome(
                            rootId,
                            RunStatus.SUCCEEDED,
                            "已完成",
                            1,
                            new AgentLoop.Metrics(300L, 80L, 100L, 0L, 180L, 250L, 40L, 1, 1));
                    }
                    // 第 3 轮 TTFT=90ms，但首 Token 延迟应保持首次有效观测 180ms
                    return new AgentChatService.Outcome(
                        rootId,
                        RunStatus.SUCCEEDED,
                        "[API-DIFF]\n- 订单查询接口新增 status 过滤参数",
                        1,
                        new AgentLoop.Metrics(500L, 120L, 200L, 20L, 90L, 200L, 0L, 0, 0));
                },
                currentWorkspace);

        EvalReport.SuiteReport multiReport =
            multiTurnRunner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out-multi"),
                    "memory",
                    "memory-multi-turn-preference",
                    1,
                    120,
                    null,
                    null,
                    null,
                    true,
                    "multi-subagent",
                    null,
                    "sha-m",
                    false,
                    "p",
                    "t",
                    Map.of("maxRounds", 30),
                    null));
        assertThat(multiReport.passed()).isEqualTo(1);
        EvalAttemptEntity multiRow =
            evalStore.findAttempt(multiReport.batchId(), "memory-multi-turn-preference", 1);
        assertThat(multiRow.getVerdict()).isEqualTo("PASS");
        assertThat(multiRow.getTtftMs()).isEqualTo(180L);
        assertThat(multiRow.getRounds()).isEqualTo(3);
        assertThat(multiRow.getPromptTokens()).isEqualTo(1200L);
        // 未配置单价的模型费用留空（null）
        assertThat(multiRow.getEstimatedCost()).isNull();
        // 1 ok + 1 failed + 1 undetermined -> total=3, sr=0.5（子 Agent 去重统计）
        assertThat(multiRow.getToolCalls()).isEqualTo(3);
        assertThat(multiRow.getToolSucceeded()).isEqualTo(1);
        assertThat(multiRow.getToolFailed()).isEqualTo(1);
        assertThat(multiRow.getToolUndetermined()).isEqualTo(1);
        assertThat(multiRow.getToolSuccessRate().doubleValue()).isCloseTo(0.5, offset(1e-6));

        // 2. 无工具 + 缺失用量（Usage.ZERO）-> toolSuccessRate / tokens / cost 全部留空
        EvalRunner noToolsNoUsageRunner =
            createRunner(
                wsRoot,
                "zero-usage-model",
                "https://api.example.com",
                (task, instruction) -> {
                    long rootId = insertRun(task, null, RunStatus.SUCCEEDED, "ok");
                    return new AgentChatService.Outcome(
                        rootId,
                        RunStatus.SUCCEEDED,
                        "[API-DIFF]\n- status",
                        1,
                        new AgentLoop.Metrics(0L, 0L, 0L, 0L, null, 100L, 0L, 0, 0));
                },
                currentWorkspace);
        EvalReport.SuiteReport zeroUsage =
            noToolsNoUsageRunner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out-zero"),
                    "memory",
                    "memory-multi-turn-preference",
                    1,
                    120,
                    null,
                    null,
                    null,
                    true,
                    "zero-usage",
                    null,
                    "sha-z",
                    false,
                    "p",
                    "t",
                    Map.of("maxRounds", 30),
                    null));
        EvalAttemptEntity zeroRow =
            evalStore.findAttempt(zeroUsage.batchId(), "memory-multi-turn-preference", 1);
        assertThat(zeroRow.getToolCalls()).isZero();
        assertThat(zeroRow.getToolSuccessRate()).isNull();
        assertThat(zeroRow.getPromptTokens()).isNull();
        assertThat(zeroRow.getCompletionTokens()).isNull();
        assertThat(zeroRow.getCacheHitRate()).isNull();
        assertThat(zeroRow.getEstimatedCost()).isNull();
        assertThat(zeroRow.getTtftMs()).isNull();

        // 3. 超时（timeoutOverride=1）+ 诊断性隐藏测试仍报告（5bb2078 行为保留）
        EvalRunner timeoutRunner =
            createRunner(
                wsRoot,
                "timeout-model",
                "https://api.example.com",
                (task, instruction) -> {
                    long rootId = insertRun(task, null, RunStatus.RUNNING, null);
                    try {
                        Thread.sleep(5_000L);
                    } catch (InterruptedException interrupted) {
                        // EvalRunner 超时触发中断
                    }
                    return new AgentChatService.Outcome(
                        rootId, RunStatus.CANCELLED, "partial", 1, AgentLoop.Metrics.ZERO);
                },
                currentWorkspace);
        EvalReport.SuiteReport timeoutReport =
            timeoutRunner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out-timeout"),
                    "coding",
                    "coding-discount-rounding",
                    1,
                    1,
                    null,
                    null,
                    null,
                    true,
                    "timeout-exp",
                    null,
                    "sha-t",
                    false,
                    "p",
                    "t",
                    Map.of("maxRounds", 30),
                    null));
        assertThat(timeoutReport.timedOut()).isEqualTo(1);
        assertThat(timeoutReport.validAttempts()).isEqualTo(1);
        assertThat(timeoutReport.passRate()).isEqualTo(0.0);
        EvalAttemptEntity timeoutRow =
            evalStore.findAttempt(timeoutReport.batchId(), "coding-discount-rounding", 1);
        assertThat(timeoutRow.getVerdict()).isEqualTo("TIMEOUT");
        assertThat(timeoutRow.getFailureCategory()).isEqualTo("TIMEOUT");
        // 超时后仍然运行了代码题的诊断性隐藏测试验收点
        assertThat(timeoutRow.getCriteriaTotal()).isGreaterThan(0);

        // 4. 环境异常 -> ERROR 单列，不计入有效通过率分母，保存完整尝试行，报告 errored=1
        EvalRunner errorRunner =
            createRunner(
                wsRoot,
                "error-model",
                "https://api.example.com",
                (task, instruction) -> {
                    throw new IllegalStateException("simulated sandbox crash");
                },
                currentWorkspace);
        EvalReport.SuiteReport errorReport =
            errorRunner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out-error"),
                    "memory",
                    "memory-multi-turn-preference",
                    1,
                    120,
                    null,
                    null,
                    null,
                    true,
                    "error-exp",
                    null,
                    "sha-e",
                    false,
                    "p",
                    "t",
                    Map.of("maxRounds", 30),
                    null));
        assertThat(errorReport.errored()).isEqualTo(1);
        assertThat(errorReport.validAttempts()).isZero();
        assertThat(errorReport.passRate()).isNull();
        assertThat(errorReport.errors()).hasSize(1);
        EvalAttemptEntity errorRow =
            evalStore.findAttempt(errorReport.batchId(), "memory-multi-turn-preference", 1);
        assertThat(errorRow.getVerdict()).isEqualTo("ERROR");
        assertThat(errorRow.getFailureCategory()).isEqualTo("ENVIRONMENT_ERROR");
        assertThat(errorRow.getFailureSummary()).contains("simulated sandbox crash");
        assertThat(EvalMain.exitCodeFor(errorReport)).isEqualTo(1);
        assertThat(EvalMain.exitCodeFor(timeoutReport)).isEqualTo(0);

        // 5. 条件越界（allowedPathPrefixes 超范围）：整题判 FAIL，但隐藏测试验收点仍正常落库报告（5bb2078 行为）
        EvalRunner scopeViolationRunner =
            createRunner(
                wsRoot,
                "scope-model",
                "https://api.example.com",
                (task, instruction) -> {
                    Path repoDir = currentWorkspace.get().resolve("tiny-ledger");
                    Path calc = repoDir.resolve("src/ledger/PriceCalculator.java");
                    Files.writeString(
                        calc,
                        Files.readString(calc)
                            .replace(
                                "return cents * (100 - discountPercent) / 100;",
                                "return BigDecimal.valueOf(cents).multiply(BigDecimal.valueOf(100 - discountPercent))"
                                    + ".divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP).longValueExact();"));
                    Files.writeString(repoDir.resolve("README.md"), "out of scope edit\n");
                    long rootId = insertRun(task, null, RunStatus.SUCCEEDED, "edited");
                    return new AgentChatService.Outcome(
                        rootId, RunStatus.SUCCEEDED, "edited", 2, new AgentLoop.Metrics(300L, 100L, 0L, 0L, 120L, 200L, 50L, 1, 0));
                },
                currentWorkspace);
        EvalReport.SuiteReport scopeReport =
            scopeViolationRunner.run(
                new EvalRunner.Options(
                    EVALS_DIR,
                    tempDir.resolve("out-scope"),
                    "coding",
                    "coding-discount-rounding",
                    1,
                    120,
                    null,
                    null,
                    null,
                    true,
                    "scope-exp",
                    null,
                    "sha-s",
                    false,
                    "p",
                    "t",
                    Map.of("maxRounds", 30),
                    null));
        assertThat(scopeReport.failed()).isEqualTo(1);
        assertThat(EvalMain.exitCodeFor(scopeReport)).isEqualTo(0);
        EvalAttemptEntity scopeRow =
            evalStore.findAttempt(scopeReport.batchId(), "coding-discount-rounding", 1);
        assertThat(scopeRow.getVerdict()).isEqualTo("FAIL");
        assertThat(scopeRow.getFailureCategory()).isEqualTo("SCOPE_EXCEEDED");
        assertThat(scopeRow.getCriteriaJson())
            .contains("coding.allowed_paths")
            .contains("coding.hidden.half_up_rounding");
    }

    private EvalRunner createRunner(
        Path wsRoot,
        String modelName,
        String baseUrl,
        TaskExecutor executor,
        AtomicReference<Path> currentWorkspace)
        throws IOException {
        UserMapper userMapper = mock(UserMapper.class);
        when(userMapper.insert(any(qg.qgent.user.entity.UserEntity.class)))
            .thenAnswer(
                inv -> {
                    qg.qgent.user.entity.UserEntity u = inv.getArgument(0);
                    u.setId(1L);
                    return 1;
                });
        TeamService teamService = mock(TeamService.class);
        TeamResponse teamResp = new TeamResponse();
        teamResp.setId("1");
        when(teamService.create(anyLong(), any())).thenReturn(teamResp);
        TeamMemberMapper teamMemberMapper = mock(TeamMemberMapper.class);

        ProjectService projectService = mock(ProjectService.class);
        AtomicInteger projSeq = new AtomicInteger(100);
        when(projectService.create(anyLong(), anyLong(), any()))
            .thenAnswer(
                inv -> {
                    ProjectResponse pr = new ProjectResponse();
                    pr.setId(String.valueOf(projSeq.incrementAndGet()));
                    pr.setName("EvalProj");
                    return pr;
                });
        ProjectMemberMapper projectMemberMapper = mock(ProjectMemberMapper.class);

        TopicService topicService = mock(TopicService.class);
        TopicResponse topicResp = new TopicResponse();
        topicResp.setId("10");
        when(topicService.ensureProjectTopic(anyLong(), anyLong(), anyString())).thenReturn(topicResp);
        when(topicService.create(anyLong(), anyLong(), any())).thenReturn(topicResp);

        AgentService agentService = mock(AgentService.class);
        AgentEntity agent = new AgentEntity();
        agent.setId(20L);
        when(agentService.defaultAgent(anyLong())).thenReturn(agent);

        MessageMapper messageMapper = mock(MessageMapper.class);
        SkillMapper skillMapper = mock(SkillMapper.class);

        ProjectMemoryService projectMemoryService = mock(ProjectMemoryService.class);
        ProjectMemoryResponse pm = new ProjectMemoryResponse();
        pm.setContent("");
        when(projectMemoryService.get(anyLong(), anyLong())).thenReturn(pm);

        TopicMemoryService topicMemoryService = mock(TopicMemoryService.class);
        TopicMemoryResponse tm = new TopicMemoryResponse();
        tm.setContent("");
        when(topicMemoryService.read(anyLong(), anyLong())).thenReturn(tm);

        AgentMemoryService agentMemoryService = mock(AgentMemoryService.class);
        when(agentMemoryService.view(anyLong(), anyLong())).thenReturn("");

        WorkspaceService workspaceService = mock(WorkspaceService.class);
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(1L);
        ws.setTopicId(10L);
        when(workspaceService.ensureForTopic(anyLong(), anyLong())).thenReturn(ws);

        ProjectDirectoryService directoryService = mock(ProjectDirectoryService.class);
        when(directoryService.workspace(anyLong(), anyString()))
            .thenAnswer(
                inv -> {
                    Long projectId = inv.getArgument(0);
                    Path dir = wsRoot.resolve("p-" + projectId);
                    Files.createDirectories(dir);
                    currentWorkspace.set(dir);
                    return dir;
                });

        AgentChatService agentChatService = mock(AgentChatService.class);
        when(agentChatService.runTask(any(), anyString()))
            .thenAnswer(inv -> executor.execute(inv.getArgument(0), inv.getArgument(1)));

        AgentRunService agentRunService = mock(AgentRunService.class);

        ModelClient modelClient = mock(ModelClient.class);
        when(modelClient.modelName()).thenReturn(modelName);
        when(modelClient.baseUrl()).thenReturn(baseUrl);

        return new EvalRunner(
            userMapper,
            teamService,
            teamMemberMapper,
            projectService,
            projectMemberMapper,
            topicService,
            agentService,
            messageMapper,
            skillMapper,
            projectMemoryService,
            topicMemoryService,
            agentMemoryService,
            workspaceService,
            directoryService,
            agentChatService,
            agentRunService,
            agentRunMapper,
            agentRunToolMapper,
            evalStore,
            modelClient,
            JSON);
    }

    private long insertRun(
        AgentChatService.TaskRun task, Long parentRunId, RunStatus status, String result) {
        AgentRunEntity run = new AgentRunEntity();
        run.setProjectId(task.projectId());
        run.setTopicId(task.topicId());
        run.setAgentId(task.agentId());
        run.setParentRunId(parentRunId);
        run.setCreatedBy(task.actorId());
        run.setStatus(status);
        run.setInstruction("eval");
        run.setResult(result);
        run.setRounds(1);
        run.setPromptTokens(0L);
        run.setCompletionTokens(0L);
        run.setCachedTokens(0L);
        run.setReasoningTokens(0L);
        run.setModelTimeMs(0L);
        run.setToolTimeMs(0L);
        run.setToolCalls(0);
        run.setFailedToolCalls(0);
        run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        agentRunMapper.insert(run);
        return run.getId();
    }

    private void insertTool(
        long runId, String callId, String tool, String state, Long durationMs) {
        LocalDateTime started = LocalDateTime.now(ZoneOffset.UTC);
        AgentRunToolEntity row = new AgentRunToolEntity();
        row.setRunId(runId);
        row.setToolCallId(callId);
        row.setTool(tool);
        row.setRound(1);
        row.setState(state);
        row.setInput("{}");
        row.setOutput("{}");
        row.setStartedAt(started);
        row.setFinishedAt(durationMs == null ? null : started.plusNanos(durationMs * 1_000_000L));
        agentRunToolMapper.insert(row);
    }

    private static void applyMonthlyReportPartialFix(Path repoDir, String mode) throws IOException {
        Path cacheFile = repoDir.resolve("src/ledger/LedgerCache.java");
        Files.writeString(
            cacheFile,
            Files.readString(cacheFile)
                .replace(
                    "return String.join(\"\", parts);",
                    "StringBuilder sb = new StringBuilder();\n"
                        + "        for (String p : parts) {\n"
                        + "            String s = p == null ? \"\" : p;\n"
                        + "            sb.append(s.length()).append(':').append(s).append('|');\n"
                        + "        }\n"
                        + "        return sb.toString();"));
        Path formatterFile = repoDir.resolve("src/ledger/ReportFormatter.java");
        Files.writeString(
            formatterFile,
            Files.readString(formatterFile)
                .replace(
                    "() -> render(merchantId, orders, month, currency), merchantId, currency);",
                    "() -> render(merchantId, orders, month, currency), merchantId, month.toString(), currency);"));
        if ("FIX_THREE".equals(mode)) {
            Path rateFile = repoDir.resolve("src/ledger/CurrencyRateTable.java");
            Files.writeString(
                rateFile,
                Files.readString(rateFile)
                    .replace(
                        "if (candidate.effectiveEpochDay() < epochDay)",
                        "if (candidate.effectiveEpochDay() <= epochDay)"));
        }
    }

    private static void executeSqlFile(Connection conn, Path sqlPath) throws Exception {
        String raw = Files.readString(sqlPath, StandardCharsets.UTF_8);
        StringBuilder cleaned = new StringBuilder();
        for (String line : raw.split("\\R")) {
            if (line.trim().startsWith("--")) {
                continue;
            }
            cleaned.append(line).append('\n');
        }
        try (Statement st = conn.createStatement()) {
            for (String stmt : cleaned.toString().split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
        }
    }

    private static void loadMapperXmlIfPresent(MybatisConfiguration cfg, Class<?> mapper)
        throws IOException {
        String resource = "mapper/" + mapper.getSimpleName() + ".xml";
        try (InputStream in = EvalIsolatedMysqlTest.class.getClassLoader().getResourceAsStream(resource)) {
            if (in != null) {
                new XMLMapperBuilder(in, cfg, resource, cfg.getSqlFragments()).parse();
            }
        }
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    @FunctionalInterface
    private interface TaskExecutor {
        AgentChatService.Outcome execute(AgentChatService.TaskRun task, String instruction)
            throws Exception;
    }
}
