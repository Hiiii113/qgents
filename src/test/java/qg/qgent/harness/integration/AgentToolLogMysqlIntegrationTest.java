package qg.qgent.harness.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.ibatis.type.EnumTypeHandler;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.github.tool.GitHubTools;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.model.ModelMessage.AssistantMessage;
import qg.qgent.harness.model.ModelMessage.ToolCall;
import qg.qgent.harness.runtime.AgentChatService;
import qg.qgent.harness.runtime.AgentLoop;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.harness.runtime.RunStreamSink;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.execution.handler.RepositoryFileResolver;
import qg.qgent.sandbox.execution.mapper.ToolExecutionLogMapper;
import qg.qgent.sandbox.execution.mapper.ToolExecutionMapper;
import qg.qgent.sandbox.execution.output.CommandOutput;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.runtime.CommandExecutionResult;
import qg.qgent.sandbox.runtime.CommandExecutor;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.service.SkillService;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;
import reactor.core.publisher.Mono;

/**
 * 隔离 MySQL 端到端行为验证（#59）：
 * 从 AgentChatService 真实运行入口驱动真实工具与 CommandExecutionService，
 * 在临时初始化的隔离 MySQL 库中执行交付的只读 SQL 查询并验收全部统计口径。
 */
class AgentToolLogMysqlIntegrationTest {
    private static String adminUrl;
    private static String dbUser;
    private static String dbPassword;
    private static String schemaName;
    private static HikariDataSource dataSource;
    private static SqlSessionTemplate sqlSession;
    private static boolean schemaCreated;

    private final ExecutorService childExecutor = Executors.newFixedThreadPool(2);
    private final ExecutorService sandboxPool = Executors.newFixedThreadPool(2);
    private final ExecutorService asyncRunner = Executors.newSingleThreadExecutor();

    @BeforeAll
    static void setupIsolatedMysql() throws Exception {
        Map<String, String> env = loadDotEnv();
        String host = envOr("QGENTS_TEST_MYSQL_HOST", env, "127.0.0.1");
        String port = envOr("QGENTS_TEST_MYSQL_PORT", env, envOr("MYSQL_HOST_PORT", env, "13306"));
        dbUser = envOr("QGENTS_TEST_MYSQL_USER", env, "root");
        dbPassword = envOr("QGENTS_TEST_MYSQL_PASSWORD", env, envOr("MYSQL_ROOT_PASSWORD", env, ""));
        Assumptions.assumeTrue(
                !dbPassword.isBlank(),
                "跳过隔离 MySQL 验证：未配置 MYSQL_ROOT_PASSWORD / QGENTS_TEST_MYSQL_PASSWORD");

        adminUrl = "jdbc:mysql://" + host + ":" + port + "/?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowMultiQueries=true";
        schemaName = "qgents_spec59_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection conn = DriverManager.getConnection(adminUrl, dbUser, dbPassword);
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE `" + schemaName + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            schemaCreated = true;
        } catch (Exception exception) {
            Assumptions.assumeTrue(false, "跳过隔离 MySQL 验证：无法连接 MySQL (" + exception.getMessage() + ")");
        }

        String schemaUrl = "jdbc:mysql://" + host + ":" + port + "/" + schemaName
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowMultiQueries=true";
        String schemaSql = Files.readString(Path.of("src/main/resources/db/qgents_schema.sql"), StandardCharsets.UTF_8);
        try (Connection conn = DriverManager.getConnection(schemaUrl, dbUser, dbPassword);
                Statement stmt = conn.createStatement()) {
            stmt.execute(schemaSql);
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + schemaName
                + "?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC");
        config.setUsername(dbUser);
        config.setPassword(dbPassword);
        config.setMaximumPoolSize(8);
        dataSource = new HikariDataSource(config);

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(EnumTypeHandler.class);
        Class<?>[] mappers = {
            AgentRunMapper.class,
            AgentRunToolMapper.class,
            ToolExecutionMapper.class,
            ToolExecutionLogMapper.class
        };
        for (Class<?> mapper : mappers) {
            configuration.addMapper(mapper);
        }
        for (Class<?> mapper : mappers) {
            loadXml(configuration, mapper);
        }
        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        sqlSession = new SqlSessionTemplate(factory);
    }

    @AfterAll
    static void tearDownIsolatedMysql() throws Exception {
        if (dataSource != null) {
            dataSource.close();
        }
        if (schemaCreated) {
            try (Connection conn = DriverManager.getConnection(adminUrl, dbUser, dbPassword);
                    Statement stmt = conn.createStatement()) {
                stmt.execute("DROP DATABASE IF EXISTS `" + schemaName + "`");
            }
        }
    }

    @AfterEach
    void shutdownExecutors() throws Exception {
        asyncRunner.shutdownNow();
        childExecutor.shutdownNow();
        sandboxPool.shutdownNow();
        asyncRunner.awaitTermination(5, TimeUnit.SECONDS);
        childExecutor.awaitTermination(5, TimeUnit.SECONDS);
        sandboxPool.awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void verifiesToolSuccessRateDurationErrorCodesCommandsSubagentCancellationAndInterruptionInMysql(
            @TempDir Path tempRoot) throws Exception {
        long projectId = 101L;
        long topicId = 202L;
        long actorId = 303L;
        long agentId = 404L;
        long workspaceId = 505L;

        ProjectDirectoryService directories = new ProjectDirectoryService(tempRoot.toString(), tempRoot.toString());
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        Path workspaceDir = paths.resolveLocal(projectId + "/workspaces/" + workspaceId);
        Files.createDirectories(workspaceDir);
        Files.writeString(workspaceDir.resolve("notes.txt"), "hello world\n", StandardCharsets.UTF_8);
        Files.writeString(workspaceDir.resolve("extra.txt"), "extra content\n", StandardCharsets.UTF_8);

        AgentRunMapper runMapper = sqlSession.getMapper(AgentRunMapper.class);
        AgentRunToolMapper toolMapper = sqlSession.getMapper(AgentRunToolMapper.class);
        ToolExecutionMapper executionMapper = sqlSession.getMapper(ToolExecutionMapper.class);
        ToolExecutionLogMapper executionLogMapper = sqlSession.getMapper(ToolExecutionLogMapper.class);

        TopicService topics = mock(TopicService.class);
        TopicEntity topic = new TopicEntity();
        topic.setId(topicId);
        topic.setProjectId(projectId);
        topic.setName("默认话题");
        when(topics.requireTopic(projectId, topicId, actorId)).thenReturn(topic);
        when(topics.memberUserIds(topicId)).thenReturn(java.util.Set.of(actorId));

        var plans = qg.qgent.support.TestPlans.empty();
        AgentStreamService streams =
                new AgentStreamService(runMapper, toolMapper, topics, mock(RealtimeHub.class),
                        mock(qg.qgent.agent.mapper.AgentMapper.class), mock(WorkspaceMapper.class),
                        mock(ProjectAccessService.class), plans);
        AgentRunService runService =
                new AgentRunService(
                        runMapper,
                        toolMapper,
                        mock(MessageService.class),
                        topics,
                        mock(ProjectAccessService.class),
                        streams);

        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        SandboxProperties sandboxProps = new SandboxProperties();
        CommandExecutor commandExecutor = mock(CommandExecutor.class);
        CountDownLatch cancelCommandStarted = new CountDownLatch(1);
        when(commandExecutor.execute(any(), anyString(), any(), any(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    List<String> cmd = invocation.getArgument(2);
                    Path outputDir = invocation.getArgument(5);
                    String first = cmd.getFirst();
                    return switch (first) {
                        case "mvn" -> commandOutput(outputDir, "", "1 test failed", 5);
                        case "broken-bin" ->
                                throw new SandboxException(
                                        HttpStatus.BAD_GATEWAY, "DOCKER_EXEC_FAILED", "无法启动命令");
                        case "timeout-bin" -> throw new InterruptedException("command timeout");
                        case "hang-cancel" -> {
                            cancelCommandStarted.countDown();
                            new CountDownLatch(1).await();
                            throw new AssertionError("cancelled command should not resume");
                        }
                        default -> commandOutput(outputDir, "ok", "", 0);
                    };
                });

        SandboxService sandboxes = mock(SandboxService.class);
        Instant now = Instant.now();
        SandboxAllocation allocation =
                new SandboxAllocation(
                        UUID.randomUUID(),
                        workspaceId,
                        projectId + "/workspaces/" + workspaceId,
                        "test",
                        "READY",
                        "TEST",
                        now,
                        now,
                        now.plusSeconds(600),
                        now.plusSeconds(3600),
                        Duration.ofSeconds(600),
                        null);
        when(sandboxes.findAllocation(allocation.getId())).thenReturn(allocation);
        when(sandboxes.create(any(), anyLong(), eq(projectId + "/workspaces/" + workspaceId), any()))
                .thenReturn(allocation);

        CommandExecutionService commandExecutions =
                new CommandExecutionService(
                        sandboxes,
                        paths,
                        new CommandRunTool(commandExecutor),
                        executionMapper,
                        executionLogMapper,
                        json,
                        sandboxProps,
                        sandboxPool,
                        Clock.systemUTC());

        WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setProjectId(projectId);
        ws.setTopicId(topicId);
        when(workspaceMapper.selectById(workspaceId)).thenReturn(ws);

        SandboxSessionManager sessions =
                new SandboxSessionManager(sandboxes, directories, commandExecutions, sandboxProps, workspaceMapper);
        SandboxCommands sandboxCommands = new SandboxCommands(sessions, commandExecutions);
        RepositoryFileResolver fileResolver = new RepositoryFileResolver();
        SandboxFiles sandboxFiles =
                new SandboxFiles(
                        paths,
                        workspaceMapper,
                        new FileReadTool(fileResolver),
                        new FileWriteTool(fileResolver, sandboxProps),
                        new FileEditTool(fileResolver, sandboxProps),
                        new FileSearchTool(fileResolver));

        WorkspaceService workspaces = mock(WorkspaceService.class);
        when(workspaces.findByTopic(projectId, topicId)).thenReturn(java.util.Optional.of(ws));
        when(workspaces.ensureForTopic(projectId, topicId)).thenReturn(ws);
        when(workspaces.require(projectId, workspaceId)).thenReturn(ws);

        AgentService agents = mock(AgentService.class);
        AgentEntity agent = new AgentEntity();
        agent.setId(agentId);
        agent.setProjectId(projectId);
        agent.setName("研发 Agent");
        agent.setStatus(AgentEntity.STATUS_ACTIVE);
        when(agents.requireActiveProjectAgent(projectId, agentId)).thenReturn(agent);

        ProjectAccessService access = mock(ProjectAccessService.class);
        when(access.isProjectAdmin(projectId, actorId)).thenReturn(true);

        ChatHistoryService history = mock(ChatHistoryService.class);
        when(history.recentMessages(actorId, projectId, topicId, 30)).thenReturn(List.of());
        SkillService skills = mock(SkillService.class);
        when(skills.publishedCatalog(actorId, projectId)).thenReturn(List.of());
        ProjectMemoryService projectMemory = mock(ProjectMemoryService.class);
        when(projectMemory.get(actorId, projectId))
                .thenReturn(new ProjectMemoryResponse(String.valueOf(projectId), "", LocalDateTime.now()));
        TopicMemoryService topicMemory = mock(TopicMemoryService.class);
        when(topicMemory.read(projectId, topicId))
                .thenReturn(new TopicMemoryResponse(String.valueOf(projectId), String.valueOf(topicId), "", null));
        AgentMemoryService agentMemory = mock(AgentMemoryService.class);
        when(agentMemory.view(projectId, agentId)).thenReturn("");
        BriefingService briefing =
                new BriefingService(
                        topics,
                        history,
                        skills,
                        projectMemory,
                        topicMemory,
                        agentMemory,
                        plans,
                        workspaces,
                        mock(WorkspaceRepositoryService.class),
                        Clock.systemUTC());

        GitHubCapability github = mock(GitHubCapability.class);
        when(github.tools(anyLong(), anyLong(), any())).thenReturn(mock(GitHubTools.class));

        // 通过 MCP 回调挂入中性返回和超长截断失败工具，与真实内置工具一起经由 AgentChatService 驱动。
        ToolCallback mixedProbe =
                ToolCallback.of(
                        "mixed_probe",
                        "mixed",
                        "{}",
                        false,
                        args -> {
                            if (args.contains("succeed")) {
                                return ToolOutput.ok("{\"ok\":true}");
                            }
                            if (args.contains("fail")) {
                                return ToolOutput.errorRaw(
                                        "PROBE_CONFLICT",
                                        "{\"detail\":\""
                                                + "x".repeat(2500)
                                                + "\",\"ok\":false,\"errorCode\":\"PROBE_CONFLICT\"}");
                            }
                            return ToolOutput.done("{\"status\":\"noted\"}");
                        });
        ToolCallback neutralOnly =
                ToolCallback.of("neutral_only", "neutral", "{}", false, args -> ToolOutput.done("plain text"));
        McpToolCallbacks mcp = mock(McpToolCallbacks.class);
        when(mcp.forRun(projectId, agentId, actorId)).thenReturn(List.of(mixedProbe, neutralOnly));

        // ---------- 场景 1（model-alpha）：失败后重试、并行调用、未知工具、混合/纯中性返回、超长截断错误码、子 Agent ----------
        AtomicInteger alphaRootStep = new AtomicInteger();
        AtomicInteger alphaChildStep = new AtomicInteger();
        ModelClient alphaModel =
                new ModelClient() {
                    @Override
                    public String modelName() {
                        return "model-alpha";
                    }

                    @Override
                    public String complete(String systemPrompt, String userPrompt) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public Mono<Reply> stream(Request request, java.util.function.Consumer<String> onTextDelta) {
                        String userText = request.messages().get(1).toString();
                        boolean isChild = userText.contains("检查 notes.txt");
                        if (isChild) {
                            int step = alphaChildStep.incrementAndGet();
                            if (step == 1) {
                                return toolCalls(
                                        new ToolCall("child-read-1", "read_file", "{\"path\":\"notes.txt\"}"));
                            }
                            return finalReply("子 Agent 已确认 notes.txt");
                        }
                        int step = alphaRootStep.incrementAndGet();
                        return switch (step) {
                            case 1 -> toolCalls(
                                    new ToolCall(
                                            "alpha-edit-fail",
                                            "edit_file",
                                            "{\"path\":\"notes.txt\",\"edits\":[{\"oldText\":\"missing\",\"newText\":\"hi\"}]}"));
                            case 2 -> toolCalls(
                                    new ToolCall("alpha-read-1", "read_file", "{\"path\":\"notes.txt\"}"),
                                    new ToolCall("alpha-read-2", "read_file", "{\"path\":\"extra.txt\"}"));
                            case 3 -> toolCalls(
                                    new ToolCall(
                                            "alpha-edit-ok",
                                            "edit_file",
                                            "{\"path\":\"notes.txt\",\"edits\":[{\"oldText\":\"hello\",\"newText\":\"hi\"}]}"));
                            case 4 -> toolCalls(
                                    new ToolCall("alpha-unknown", "nonexistent_tool", "{}"),
                                    new ToolCall("alpha-probe-ok", "mixed_probe", "{\"mode\":\"succeed\"}"),
                                    new ToolCall("alpha-probe-fail", "mixed_probe", "{\"mode\":\"fail\"}"),
                                    new ToolCall("alpha-probe-neutral", "mixed_probe", "{\"mode\":\"neutral\"}"),
                                    new ToolCall("alpha-neutral-only", "neutral_only", "{}"));
                            case 5 -> toolCalls(
                                    new ToolCall(
                                            "alpha-start-child",
                                            "start_subagent",
                                            "{\"instruction\":\"检查 notes.txt\"}"));
                            case 6 -> {
                                String childRunId = startedChildRunId(request);
                                yield toolCalls(
                                        new ToolCall(
                                                "alpha-wait-child",
                                                "wait_subagent",
                                                "{\"runId\":\"" + childRunId + "\",\"waitSeconds\":10}"));
                            }
                            default -> finalReply("alpha 完成");
                        };
                    }
                };

        AgentChatService alphaChat =
                chatService(
                        alphaModel,
                        github,
                        sandboxCommands,
                        workspaces,
                        json,
                        briefing,
                        skills,
                        history,
                        runService,
                        streams,
                        sessions,
                        sandboxFiles,
                        projectMemory,
                        topicMemory,
                        agentMemory,
                        agents,
                        access,
                        mcp);

        AgentChatService.Outcome alphaOutcome =
                alphaChat.runTask(
                        AgentChatService.TaskRun.forTask(agentId, projectId, topicId, actorId, false),
                        "执行 alpha 场景");
        assertThat(alphaOutcome.status()).isEqualTo(RunStatus.SUCCEEDED);

        // ---------- 场景 2（model-beta）：同运行多次命令（非零退出、启动失败、超时）+ 模型对比 ----------
        AtomicInteger betaStep = new AtomicInteger();
        ModelClient betaModel =
                new ModelClient() {
                    @Override
                    public String modelName() {
                        return "model-beta";
                    }

                    @Override
                    public String complete(String systemPrompt, String userPrompt) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public Mono<Reply> stream(Request request, java.util.function.Consumer<String> onTextDelta) {
                        int step = betaStep.incrementAndGet();
                        return switch (step) {
                            case 1 -> toolCalls(
                                    new ToolCall("beta-cmd-nonzero", "run_command", "{\"command\":[\"mvn\",\"test\"]}"));
                            case 2 -> toolCalls(
                                    new ToolCall("beta-cmd-startfail", "run_command", "{\"command\":[\"broken-bin\"]}"));
                            case 3 -> toolCalls(
                                    new ToolCall(
                                            "beta-cmd-timeout",
                                            "run_command",
                                            "{\"command\":[\"timeout-bin\"],\"timeoutSeconds\":5}"));
                            case 4 -> toolCalls(
                                    new ToolCall(
                                            "beta-edit-fail",
                                            "edit_file",
                                            "{\"path\":\"notes.txt\",\"edits\":[{\"oldText\":\"missing\",\"newText\":\"bye\"}]}"));
                            default -> finalReply("beta 完成");
                        };
                    }
                };

        AgentChatService betaChat =
                chatService(
                        betaModel,
                        github,
                        sandboxCommands,
                        workspaces,
                        json,
                        briefing,
                        skills,
                        history,
                        runService,
                        streams,
                        sessions,
                        sandboxFiles,
                        projectMemory,
                        topicMemory,
                        agentMemory,
                        agents,
                        access,
                        mcp);

        AgentChatService.Outcome betaOutcome =
                betaChat.runTask(
                        AgentChatService.TaskRun.forTask(agentId, projectId, topicId, actorId, false),
                        "执行 beta 命令场景");
        assertThat(betaOutcome.status()).isEqualTo(RunStatus.SUCCEEDED);

        // ---------- 场景 3（model-beta）：取消运行中工具调用 ----------
        AtomicInteger cancelStep = new AtomicInteger();
        ModelClient cancelModel =
                new ModelClient() {
                    @Override
                    public String modelName() {
                        return "model-beta";
                    }

                    @Override
                    public String complete(String systemPrompt, String userPrompt) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public Mono<Reply> stream(Request request, java.util.function.Consumer<String> onTextDelta) {
                        if (cancelStep.incrementAndGet() == 1) {
                            return toolCalls(
                                    new ToolCall("beta-cmd-cancel", "run_command", "{\"command\":[\"hang-cancel\"]}"));
                        }
                        return finalReply("不应到达");
                    }
                };
        AgentChatService cancelChat =
                chatService(
                        cancelModel,
                        github,
                        sandboxCommands,
                        workspaces,
                        json,
                        briefing,
                        skills,
                        history,
                        runService,
                        streams,
                        sessions,
                        sandboxFiles,
                        projectMemory,
                        topicMemory,
                        agentMemory,
                        agents,
                        access,
                        mcp);

        Future<AgentChatService.Outcome> cancellingFuture =
                asyncRunner.submit(
                        () ->
                                cancelChat.runTask(
                                        AgentChatService.TaskRun.forTask(
                                                agentId, projectId, topicId, actorId, false),
                                        "会被取消的命令"));
        assertThat(cancelCommandStarted.await(5, TimeUnit.SECONDS)).isTrue();
        Long runningCancelId = findRunningRunIdByInstruction("会被取消的命令");
        assertThat(runService.cancelRoot(runningCancelId)).isEqualTo(1);
        AgentChatService.Outcome cancelOutcome = cancellingFuture.get(10, TimeUnit.SECONDS);
        assertThat(cancelOutcome.status()).isEqualTo(RunStatus.CANCELLED);

        // ---------- 场景 4：服务重启中断恢复（悬挂 running -> interrupted 且不填 finished_at）+ 1 条进行中 ----------
        AgentRunEntity crashedRun =
                runService.startRoot(agentId, projectId, topicId, null, actorId, "崩溃前的运行");
        crashedRun.setModelName("model-alpha");
        runService.save(crashedRun);
        RunStreamSink crashedSink = streams.sink(crashedRun);
        crashedSink.toolStarted("call-interrupted", "slow_tool", "{\"step\":1}");
        runService.failInterruptedRuns();

        AgentRunEntity liveRun =
                runService.startRoot(agentId, projectId, topicId, null, actorId, "正在运行的任务");
        liveRun.setModelName("model-alpha");
        runService.save(liveRun);
        RunStreamSink liveSink = streams.sink(liveRun);
        liveSink.toolStarted("call-running", "slow_tool", "{\"step\":2}");

        // ---------- 执行交付的只读 SQL 查询并验收全部口径 ----------
        List<String> queries = loadSqlStatements("src/main/resources/db/tool_call_queries.sql");
        assertThat(queries).hasSize(5);

        // Query 1: 按工具聚合
        Map<String, Map<String, Object>> byTool = indexBy(runQuery(queries.get(0)), "tool");

        // mixed_probe: 1 ok + 1 failed + 1 unknown -> total = 3, success_rate = 0.5000 (50%)
        assertThat(byTool).containsKey("mixed_probe");
        Map<String, Object> mixed = byTool.get("mixed_probe");
        assertThat(longVal(mixed, "total_calls")).isEqualTo(3L);
        assertThat(longVal(mixed, "ok_calls")).isEqualTo(1L);
        assertThat(longVal(mixed, "failed_calls")).isEqualTo(1L);
        assertThat(longVal(mixed, "unknown_calls")).isEqualTo(1L);
        assertThat(decimalVal(mixed, "success_rate")).isEqualByComparingTo("0.5000");
        assertThat(longVal(mixed, "timed_calls")).isEqualTo(3L);
        assertThat(mixed.get("avg_duration_ms")).isNotNull();

        // neutral_only: 仅有未知结果时成功率为空
        Map<String, Object> neutral = byTool.get("neutral_only");
        assertThat(longVal(neutral, "total_calls")).isEqualTo(1L);
        assertThat(longVal(neutral, "unknown_calls")).isEqualTo(1L);
        assertThat(neutral.get("success_rate")).isNull();

        // read_file: 根运行并行 2 次 + 子 Agent 1 次 = 3 次（不叠加根运行汇总数）
        Map<String, Object> readFile = byTool.get("read_file");
        assertThat(longVal(readFile, "total_calls")).isEqualTo(3L);
        assertThat(longVal(readFile, "ok_calls")).isEqualTo(3L);
        assertThat(decimalVal(readFile, "success_rate")).isEqualByComparingTo("1.0000");

        // edit_file: alpha 失败后重试成功 (1 fail + 1 ok) + beta 失败 (1 fail) = total 3, ok 1, failed 2
        Map<String, Object> editFile = byTool.get("edit_file");
        assertThat(longVal(editFile, "total_calls")).isEqualTo(3L);
        assertThat(longVal(editFile, "ok_calls")).isEqualTo(1L);
        assertThat(longVal(editFile, "failed_calls")).isEqualTo(2L);

        // run_command: 1 ok (非零退出) + 2 failed (启动失败 + 超时) + 1 cancelled = total 4, success_rate = 0.3333
        Map<String, Object> runCmd = byTool.get("run_command");
        assertThat(longVal(runCmd, "total_calls")).isEqualTo(4L);
        assertThat(longVal(runCmd, "ok_calls")).isEqualTo(1L);
        assertThat(longVal(runCmd, "failed_calls")).isEqualTo(2L);
        assertThat(longVal(runCmd, "cancelled_calls")).isEqualTo(1L);
        assertThat(decimalVal(runCmd, "success_rate")).isEqualByComparingTo("0.3333");

        // slow_tool: 1 interrupted + 1 running，均无 finished_at -> timed_calls = 0, avg_duration_ms IS NULL（不按 0ms 统计）
        Map<String, Object> slowTool = byTool.get("slow_tool");
        assertThat(longVal(slowTool, "total_calls")).isEqualTo(2L);
        assertThat(longVal(slowTool, "running_calls")).isEqualTo(1L);
        assertThat(longVal(slowTool, "interrupted_calls")).isEqualTo(1L);
        assertThat(slowTool.get("success_rate")).isNull();
        assertThat(longVal(slowTool, "timed_calls")).isEqualTo(0L);
        assertThat(slowTool.get("avg_duration_ms")).isNull();
        assertThat(slowTool.get("p50_duration_ms")).isNull();
        assertThat(slowTool.get("p95_duration_ms")).isNull();
        assertThat(slowTool.get("max_duration_ms")).isNull();

        // Query 2: 按工具与稳定错误码分组
        List<Map<String, Object>> errors = runQuery(queries.get(1));
        Map<String, Long> errorCounts = new LinkedHashMap<>();
        for (Map<String, Object> row : errors) {
            errorCounts.put(row.get("tool") + ":" + row.get("error_code"), longVal(row, "failed_calls"));
        }
        assertThat(errorCounts)
                .containsEntry("edit_file:EDIT_TEXT_NOT_FOUND", 2L)
                .containsEntry("nonexistent_tool:TOOL_NOT_FOUND", 1L)
                .containsEntry("mixed_probe:PROBE_CONFLICT", 1L)
                .containsEntry("run_command:DOCKER_EXEC_FAILED", 1L)
                .containsEntry("run_command:TOOL_EXECUTION_TIMED_OUT", 1L);

        // 验证超长输出被截断且不含错误码原文，但 agent_run_tools.error_code 完整保留
        AgentRunToolEntity truncatedProbe =
                toolMapper.byRunIds(List.of(alphaOutcome.runId())).stream()
                        .filter(t -> "alpha-probe-fail".equals(t.getToolCallId()))
                        .findFirst()
                        .orElseThrow();
        assertThat(truncatedProbe.getOutput()).hasSize(2001).doesNotContain("PROBE_CONFLICT");
        assertThat(truncatedProbe.getErrorCode()).isEqualTo("PROBE_CONFLICT");

        // Query 3: 按模型对比（且区分根运行与子 Agent，避免重复统计）
        List<Map<String, Object>> byModel = runQuery(queries.get(2));
        Map<String, Map<String, Object>> modelTool = new LinkedHashMap<>();
        for (Map<String, Object> row : byModel) {
            modelTool.put(row.get("model_name") + ":" + row.get("tool"), row);
        }
        assertThat(decimalVal(modelTool.get("model-alpha:edit_file"), "success_rate"))
                .isEqualByComparingTo("0.5000");
        assertThat(decimalVal(modelTool.get("model-beta:edit_file"), "success_rate"))
                .isEqualByComparingTo("0.0000");
        assertThat(longVal(modelTool.get("model-alpha:read_file"), "root_calls")).isEqualTo(2L);
        assertThat(longVal(modelTool.get("model-alpha:read_file"), "subagent_calls")).isEqualTo(1L);
        assertThat(longVal(modelTool.get("model-alpha:read_file"), "total_calls")).isEqualTo(3L);

        // Query 4: 命令工具关联 tool_executions，同一运行中的多个命令精确对应
        Map<String, Map<String, Object>> commandsByCall = indexBy(runQuery(queries.get(3)), "tool_call_id");
        assertThat(commandsByCall).containsKeys(
                "beta-cmd-nonzero", "beta-cmd-startfail", "beta-cmd-timeout", "beta-cmd-cancel");

        Map<String, Object> nonZeroRow = commandsByCall.get("beta-cmd-nonzero");
        assertThat(nonZeroRow.get("run_id")).isEqualTo(betaOutcome.runId());
        assertThat(nonZeroRow.get("tool_state")).isEqualTo("ok");
        assertThat(nonZeroRow.get("tool_error_code")).isNull();
        assertThat(nonZeroRow.get("execution_status")).isEqualTo("SUCCEEDED");
        assertThat(nonZeroRow.get("exit_code")).isEqualTo(5);

        Map<String, Object> startFailRow = commandsByCall.get("beta-cmd-startfail");
        assertThat(startFailRow.get("run_id")).isEqualTo(betaOutcome.runId());
        assertThat(startFailRow.get("tool_state")).isEqualTo("failed");
        assertThat(startFailRow.get("tool_error_code")).isEqualTo("DOCKER_EXEC_FAILED");
        assertThat(startFailRow.get("execution_status")).isEqualTo("FAILED");
        assertThat(startFailRow.get("exit_code")).isNull();

        Map<String, Object> timeoutRow = commandsByCall.get("beta-cmd-timeout");
        assertThat(timeoutRow.get("run_id")).isEqualTo(betaOutcome.runId());
        assertThat(timeoutRow.get("tool_state")).isEqualTo("failed");
        assertThat(timeoutRow.get("tool_error_code")).isEqualTo("TOOL_EXECUTION_TIMED_OUT");
        assertThat(timeoutRow.get("execution_status")).isEqualTo("TIMED_OUT");
        assertThat(timeoutRow.get("exit_code")).isNull();

        Map<String, Object> cancelledRow = commandsByCall.get("beta-cmd-cancel");
        assertThat(cancelledRow.get("run_id")).isEqualTo(cancelOutcome.runId());
        assertThat(cancelledRow.get("tool_state")).isEqualTo("cancelled");
        assertThat(cancelledRow.get("tool_error_code")).isNull();
        assertThat(cancelledRow.get("execution_status")).isEqualTo("CANCELLED");
        assertThat(cancelledRow.get("exit_code")).isNull();

        // Query 5: 单次调用明细（验证 interrupted/running 耗时为 NULL，已完成调用耗时非空且 >= 0）
        Map<String, Map<String, Object>> details = indexBy(runQuery(queries.get(4)), "tool_call_id");
        assertThat(details.get("call-interrupted").get("state")).isEqualTo("interrupted");
        assertThat(details.get("call-interrupted").get("finished_at")).isNull();
        assertThat(details.get("call-interrupted").get("duration_ms")).isNull();
        assertThat(details.get("call-running").get("state")).isEqualTo("running");
        assertThat(details.get("call-running").get("duration_ms")).isNull();
        assertThat(details.get("child-read-1").get("run_scope")).isEqualTo("subagent");
        assertThat(details.get("child-read-1").get("parent_run_id")).isEqualTo(alphaOutcome.runId());
        assertThat(decimalVal(details.get("alpha-edit-ok"), "duration_ms")).isGreaterThanOrEqualTo(BigDecimal.ZERO);
    }

    private AgentChatService chatService(
            ModelClient model,
            GitHubCapability github,
            SandboxCommands sandboxCommands,
            WorkspaceService workspaces,
            ObjectMapper json,
            BriefingService briefing,
            SkillService skills,
            ChatHistoryService history,
            AgentRunService runService,
            AgentStreamService streams,
            SandboxSessionManager sessions,
            SandboxFiles sandboxFiles,
            ProjectMemoryService projectMemory,
            TopicMemoryService topicMemory,
            AgentMemoryService agentMemory,
            AgentService agents,
            ProjectAccessService access,
            McpToolCallbacks mcp) {
        AgentLoop loop = new AgentLoop(model, json, 12, 4, Duration.ofSeconds(30));
        return new AgentChatService(
                github,
                sandboxCommands,
                workspaces,
                mock(WorkspaceRepositoryService.class),
                loop,
                json,
                briefing,
                skills,
                history,
                mock(MessageService.class),
                runService,
                streams,
                sessions,
                sandboxFiles,
                mock(AttachmentService.class),
                projectMemory,
                topicMemory,
                agentMemory,
                agents,
                mock(AgentApplicationService.class),
                access,
                mcp,
                childExecutor,
                4,
                qg.qgent.harness.metrics.HarnessMetrics.noop(),
                qg.qgent.support.TestPlans.empty());
    }

    private static Mono<ModelClient.Reply> toolCalls(ToolCall... calls) {
        return Mono.just(new ModelClient.Reply(new AssistantMessage("", List.of(calls), null), "tool_calls"));
    }

    private static Mono<ModelClient.Reply> finalReply(String text) {
        return Mono.just(new ModelClient.Reply(new AssistantMessage(text, List.of(), null), "stop"));
    }

    private static String startedChildRunId(ModelClient.Request request) {
        var response = request.messages().stream()
                .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                .map(ModelMessage.ToolResponseMessage.class::cast)
                .flatMap(message -> message.responses().stream())
                .filter(result -> "alpha-start-child".equals(result.id()))
                .findFirst()
                .orElseThrow();
        var match = java.util.regex.Pattern.compile("runId=(\\d+)").matcher(response.responseData());
        assertThat(match.find()).as("Missing runId in %s", response.responseData()).isTrue();
        return match.group(1);
    }

    private static CommandExecutionResult commandOutput(
            Path directory, String stdout, String stderr, int code) throws IOException {
        try (var out = new CommandOutput.LimitedOutputStream(16000, directory.resolve("stdout"));
                var err = new CommandOutput.LimitedOutputStream(16000, directory.resolve("stderr"))) {
            out.write(stdout.getBytes(StandardCharsets.UTF_8));
            err.write(stderr.getBytes(StandardCharsets.UTF_8));
            return new CommandExecutionResult(code, out.lines(), err.lines());
        }
    }

    private Long findRunningRunIdByInstruction(String instruction) throws Exception {
        try (Connection conn = dataSource.getConnection();
                var ps = conn.prepareStatement("SELECT id FROM agent_runs WHERE instruction = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, instruction);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private List<Map<String, Object>> runQuery(String sql) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(sql)) {
            ResultSetMetaData meta = rs.getMetaData();
            int cols = meta.getColumnCount();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= cols; i++) {
                    row.put(meta.getColumnLabel(i), rs.getObject(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static List<String> loadSqlStatements(String path) throws IOException {
        String content = Files.readString(Path.of(path), StandardCharsets.UTF_8);
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : content.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                String sql = current.toString().strip();
                statements.add(sql.substring(0, sql.length() - 1));
                current.setLength(0);
            }
        }
        return statements;
    }

    private static Map<String, Map<String, Object>> indexBy(List<Map<String, Object>> rows, String key) {
        Map<String, Map<String, Object>> indexed = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            indexed.put(String.valueOf(row.get(key)), row);
        }
        return indexed;
    }

    private static long longVal(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }

    private static BigDecimal decimalVal(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value instanceof BigDecimal bd ? bd : new BigDecimal(value.toString());
    }

    private static void loadXml(MybatisConfiguration configuration, Class<?> mapper) throws IOException {
        String resource = "mapper/" + mapper.getSimpleName() + ".xml";
        try (InputStream input = mapper.getClassLoader().getResourceAsStream(resource)) {
            if (input != null) {
                new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
            }
        }
    }

    private static Map<String, String> loadDotEnv() throws IOException {
        Path file = Path.of(".env");
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int idx = trimmed.indexOf('=');
            if (idx > 0) {
                values.put(trimmed.substring(0, idx).strip(), trimmed.substring(idx + 1).strip());
            }
        }
        return values;
    }

    private static String envOr(String key, Map<String, String> dotEnv, String fallback) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env;
        String prop = System.getProperty(key);
        if (prop != null && !prop.isBlank()) return prop;
        String fileVal = dotEnv.get(key);
        if (fileVal != null && !fileVal.isBlank()) return fileVal;
        return fallback;
    }
}
