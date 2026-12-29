package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.model.AiModelProperties;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.support.TestPlans;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceOperationLock;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * End-to-end verification of Ticket #66 through {@link AgentChatService#runTask} with real
 * {@link BriefingService}, {@link WorkspaceService}, {@link WorkspaceRepositoryService},
 * {@link ProjectDirectoryService}, and {@link qg.qgent.workspace.tool.WorkspaceTools}.
 */
class WorkspaceEnvironmentFlowTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-14T15:30:00Z"), ZoneOffset.UTC);

    @TempDir Path tempDir;

    private final ExecutorService childExecutor = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        childExecutor.shutdownNow();
    }

    @Test
    void plainQaCreatesZeroWorkspaceRowsDirectoriesOrSandboxes() {
        Fixture fx = new Fixture(tempDir, childExecutor);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            return reply("HTTP GET and PUT are idempotent.");
                        });

        AgentChatService.Outcome outcome =
                fx.service.runTask(fx.task(), "什么是 HTTP 幂等性？");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(requests).hasSize(1);
        ModelMessage.UserMessage initialUser = userMessage(requests.getFirst());
        assertThat(initialUser.text())
                .contains(
                        "<environment>",
                        "Date: 2026-12-14",
                        "Model: test-model",
                        "OS: Linux (Docker sandbox)",
                        "Sandbox working directory: /workspace",
                        "Workspace: none (not created yet)",
                        "Prepared repositories: none");

        verify(fx.workspaceMapper, never()).insert(any(WorkspaceEntity.class));
        assertThat(tempDir.resolve(fx.projectId.toString())).doesNotExist();
        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
        verify(fx.sandboxCommands, never()).run(anyLong(), anyString(), anyList(), anyInt());
        verify(fx.sandboxCommands, never()).git(anyLong(), anyList(), anyMap());
    }

    @Test
    void multiRepoSnapshotAndWorkspaceSwitchAppendToolResultWithoutRewritingPrefix()
            throws IOException {
        Fixture fx = new Fixture(tempDir, childExecutor);
        WorkspaceEntity conversationWs = fx.registerWorkspace(11L, fx.topicId);
        WorkspaceEntity isoWs = fx.registerWorkspace(21L, null);
        fx.registerImportedRepo(42L, "owner/backend");
        fx.registerImportedRepo(43L, "owner/frontend");

        String backendDefaultSha = "abcdef1234567890abcdef1234567890abcdef12";
        String frontendDefaultSha = "9876543210fedcba9876543210fedcba98765432";
        String backendIsoSha = "11223344556677889900aabbccddeeff00112233";

        fx.createPreparedWorktree(
                conversationWs, 42L, "owner/backend", "qgents/ws-11-repo-42", backendDefaultSha);
        fx.createPreparedWorktree(
                conversationWs, 43L, "owner/frontend", "qgents/ws-11-repo-43", frontendDefaultSha);
        fx.createPreparedWorktree(isoWs, 42L, "owner/backend", "feat/iso", backendIsoSha);
        // Place AGENTS.md inside the conversation repo to verify it is never auto-loaded.
        Files.writeString(
                fx.directories.worktreePath(fx.projectId, "11", 42L).resolve("AGENTS.md"),
                "SECRET_AGENTS_MD_MUST_NOT_LOAD");

        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            return switch (round.incrementAndGet()) {
                                case 1 ->
                                        toolCall(
                                                "c-use",
                                                "use_workspace",
                                                "{\"workspaceId\":\"21\"}");
                                default -> reply("Switched to workspace 21.");
                            };
                        });

        AgentChatService.Outcome outcome = fx.service.runTask(fx.task(), "切换到隔离工作区 21");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(requests).hasSize(2);

        ModelClient.Request round1 = requests.get(0);
        ModelClient.Request round2 = requests.get(1);

        ModelMessage.UserMessage round1User = userMessage(round1);
        assertThat(round1User.text())
                .contains(
                        "Workspace: 11 (conversation)",
                        "repo=owner/backend, path=42, branch=qgents/ws-11-repo-42, head=abcdef1",
                        "repo=owner/frontend, path=43, branch=qgents/ws-11-repo-43, head=9876543")
                .doesNotContain("SECRET_AGENTS_MD_MUST_NOT_LOAD", backendDefaultSha, frontendDefaultSha);

        // Switching only appends the tool result and never rewrites the earlier prompt prefix.
        assertThat(round2.messages().get(0)).isEqualTo(round1.messages().get(0));
        assertThat(round2.messages().get(1)).isEqualTo(round1.messages().get(1));

        ModelMessage.ToolResponse switchResponse =
                round2.messages().stream()
                        .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                        .map(ModelMessage.ToolResponseMessage.class::cast)
                        .flatMap(msg -> msg.responses().stream())
                        .findFirst()
                        .orElseThrow();
        assertThat(switchResponse.name()).isEqualTo("use_workspace");
        assertThat(switchResponse.responseData())
                .contains(
                        "Selected workspace 21.",
                        "Prepared repositories:",
                        "repo=owner/backend, path=42, branch=feat/iso, head=1122334")
                .doesNotContain("\"ok\"", backendIsoSha);

        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
    }

    @Test
    void preparingOtherWorkspaceDoesNotChangeSelectionOrRunRecord() throws IOException {
        Fixture fx = new Fixture(tempDir, childExecutor);
        fx.registerWorkspace(11L, fx.topicId);
        WorkspaceEntity isoWs = fx.registerWorkspace(21L, null);
        fx.registerImportedRepo(42L, "owner/backend");
        fx.createPreparedWorktree(
                isoWs,
                42L,
                "owner/backend",
                "feat/iso",
                "11223344556677889900aabbccddeeff00112233");
        List<Long> writtenWorkspaces = new CopyOnWriteArrayList<>();
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation ->
                                switch (rounds.incrementAndGet()) {
                                    case 1 ->
                                            toolCall(
                                                    "c-prepare",
                                                    "prepare_workspace",
                                                    "{\"workspaceId\":\"21\",\"repositories\":[{\"providerRepositoryId\":\"42\"}]}");
                                    case 2 ->
                                            toolCall(
                                                    "c-write",
                                                    "write_file",
                                                    "{\"path\":\"README.md\",\"content\":\"note\"}");
                                    default -> reply("Done.");
                                });
        when(fx.codeAccess.writeFile(anyLong(), anyString(), anyString()))
                .thenAnswer(
                        invocation -> {
                            writtenWorkspaces.add(invocation.getArgument(0));
                            return ToolOutput.ok("Wrote README.md.");
                        });

        AgentChatService.Outcome outcome =
                fx.service.runTask(fx.task(), "准备另一个工作区但不切换");

        assertThat(outcome.status()).as(outcome.text()).isEqualTo(RunStatus.SUCCEEDED);
        verify(fx.sessions).acquire(anyLong(), eq(fx.projectId), eq(21L));
        verify(fx.sessions).acquireLease(anyLong(), eq(fx.projectId), eq(11L));
        verify(fx.streams, never()).workspaceChanged(anyLong(), eq(isoWs));
        assertThat(writtenWorkspaces).containsExactly(11L);
        assertThat(fx.rootRun.get()).isNotNull();
        assertThat(fx.rootRun.get().getWorkspaceId()).isEqualTo(11L);
    }

    @Test
    void reacquiresSandboxWhenReclaimedMidRun() {
        Fixture fx = new Fixture(tempDir, childExecutor);
        fx.registerWorkspace(11L, fx.topicId);
        when(fx.sessions.holdsSandbox(eq(11L), anyLong())).thenReturn(false);
        when(fx.sandboxCommands.run(eq(11L), anyString(), anyList(), anyInt()))
                .thenReturn(ToolOutput.ok("ok"));
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation ->
                                switch (rounds.incrementAndGet()) {
                                    case 1 ->
                                            toolCall(
                                                    "c-cmd-1",
                                                    "run_command",
                                                    "{\"command\":\"echo first\"}");
                                    case 2 ->
                                            toolCall(
                                                    "c-cmd-2",
                                                    "run_command",
                                                    "{\"command\":\"echo second\"}");
                                    default -> reply("Done.");
                                });

        AgentChatService.Outcome outcome =
                fx.service.runTask(fx.task(), "连续两次执行命令");

        assertThat(outcome.status()).as(outcome.text()).isEqualTo(RunStatus.SUCCEEDED);
        verify(fx.sessions, times(2)).acquire(anyLong(), eq(fx.projectId), eq(11L));
    }

    @Test
    void subagentInheritsParentSelectedWorkspaceInStartupSnapshot() throws IOException {
        Fixture fx = new Fixture(tempDir, childExecutor);
        WorkspaceEntity conversationWs = fx.registerWorkspace(11L, fx.topicId);
        WorkspaceEntity isoWs = fx.registerWorkspace(21L, null);
        fx.registerImportedRepo(42L, "owner/backend");
        fx.createPreparedWorktree(
                conversationWs,
                42L,
                "owner/backend",
                "qgents/ws-11-repo-42",
                "aaaaaaa000000000000000000000000000000000");
        fx.createPreparedWorktree(
                isoWs,
                42L,
                "owner/backend",
                "feat/subagent-branch",
                "bbbbbbb111111111111111111111111111111111");

        AtomicInteger rootRound = new AtomicInteger();
        AtomicReference<ModelClient.Request> childRequest = new AtomicReference<>();
        AtomicReference<ModelClient.Request> rootRound1 = new AtomicReference<>();
        AtomicReference<ModelClient.Request> rootRound2 = new AtomicReference<>();

        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request request = invocation.getArgument(0);
                            if (systemPrompt(request).contains("temporary subagent")) {
                                childRequest.set(request);
                                return reply("Subagent inspected workspace 21.");
                            }
                            return switch (rootRound.incrementAndGet()) {
                                case 1 -> {
                                    rootRound1.set(request);
                                    yield toolCall(
                                            "c-use",
                                            "use_workspace",
                                            "{\"workspaceId\":\"21\"}");
                                }
                                case 2 -> {
                                    rootRound2.set(request);
                                    yield toolCall(
                                            "c-sub",
                                            "start_subagent",
                                            "{\"instruction\":\"inspect backend repo\"}");
                                }
                                default -> reply("Parent completed with subagent.");
                            };
                        });

        AgentChatService.Outcome outcome =
                fx.service.runTask(fx.task(), "切到工作区 21 后派子 Agent 检查代码");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(childRequest.get()).isNotNull();
        ModelMessage.UserMessage childUser = userMessage(childRequest.get());
        assertThat(childUser.text())
                .contains(
                        "<environment>",
                        "Workspace: 21 (selected)",
                        "repo=owner/backend, path=42, branch=feat/subagent-branch, head=bbbbbbb")
                .doesNotContain("not created yet", "aaaaaaa");

        // Parent's initial prompt prefix remained untouched across switch and delegation.
        assertThat(rootRound2.get().messages().get(0))
                .isEqualTo(rootRound1.get().messages().get(0));
        assertThat(rootRound2.get().messages().get(1))
                .isEqualTo(rootRound1.get().messages().get(1));
    }

    @Test
    void conversationCreatesItsOwnWorkspaceOnFirstWriteAndReusesLeaseAcrossRuns()
            throws IOException {
        Fixture fx = new Fixture(tempDir, childExecutor);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request request = invocation.getArgument(0);
                            requests.add(request);
                            return rounds.incrementAndGet() % 2 == 1
                                    ? toolCall(
                                            "c-write",
                                            "write_file",
                                            "{\"path\":\"README.md\",\"content\":\"note\"}")
                                    : reply("Done.");
                        });
        when(fx.codeAccess.writeFile(anyLong(), anyString(), anyString()))
                .thenReturn(ToolOutput.ok("Wrote README.md."));

        AgentChatService.Outcome first = fx.service.runTask(fx.task(), "检查代码");
        AgentChatService.Outcome second = fx.service.runTask(fx.task(), "继续检查代码");

        assertThat(first.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(second.status()).as(second.text()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fx.storedWorkspaces).hasSize(1);
        WorkspaceEntity workspace = fx.storedWorkspaces.getFirst();
        assertThat(workspace.getTopicId()).isEqualTo(fx.topicId);
        verify(fx.sessions, times(2))
                .acquireLease(anyLong(), eq(fx.projectId), eq(workspace.getId()));
        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
        verify(fx.codeAccess, times(2))
                .writeFile(eq(workspace.getId()), eq("README.md"), eq("note"));
        assertThat(userMessage(requests.getFirst()).text())
                .contains("Workspace: none (not created yet)");
        assertThat(userMessage(requests.get(2)).text())
                .contains("Workspace: " + workspace.getId() + " (conversation)");
    }

    @Test
    void directChatCreatesItsOwnWorkspaceOnlyWhenCodeWriteIsUsed() throws IOException {
        Fixture fx = new Fixture(tempDir, childExecutor);
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation ->
                                rounds.incrementAndGet() == 1
                                        ? toolCall(
                                                "c-write",
                                                "write_file",
                                                "{\"path\":\"README.md\",\"content\":\"note\"}")
                                        : reply("Done."));
        when(fx.codeAccess.writeFile(anyLong(), anyString(), anyString()))
                .thenReturn(ToolOutput.ok("Wrote README.md."));

        AgentChatService.Outcome outcome =
                fx.service.runTask(
                        AgentChatService.TaskRun.forTask(
                                fx.agentId, fx.projectId, fx.topicId, fx.actorId, true),
                        "检查代码");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fx.storedWorkspaces)
                .singleElement()
                .satisfies(workspace -> assertThat(workspace.getTopicId()).isEqualTo(fx.topicId));
        WorkspaceEntity workspace = fx.storedWorkspaces.getFirst();
        verify(fx.sessions).acquireLease(anyLong(), eq(fx.projectId), eq(workspace.getId()));
        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
    }

    @Test
    void differentTopicsCreateAndUseSeparateConversationWorkspaces() throws IOException {
        Fixture fx = new Fixture(tempDir, childExecutor);
        Long secondTopicId = TestIds.next();
        fx.registerTopic(secondTopicId, "第二个 Topic");
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        List<Long> workspacesWritten = new CopyOnWriteArrayList<>();
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            return rounds.incrementAndGet() % 2 == 1
                                    ? toolCall(
                                            "c-write",
                                            "write_file",
                                            "{\"path\":\"README.md\",\"content\":\"note\"}")
                                    : reply("Done.");
                        });
        when(fx.codeAccess.writeFile(anyLong(), anyString(), anyString()))
                .thenAnswer(
                        invocation -> {
                            workspacesWritten.add(invocation.getArgument(0));
                            return ToolOutput.ok("Wrote README.md.");
                        });

        AgentChatService.Outcome first = fx.service.runTask(fx.task(), "检查第一个 Topic");
        fx.lookupTopic.set(secondTopicId);
        AgentChatService.Outcome second =
                fx.service.runTask(
                        AgentChatService.TaskRun.forTask(
                                fx.agentId, fx.projectId, secondTopicId, fx.actorId, false),
                        "检查第二个 Topic");

        assertThat(first.status()).as(first.text()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(second.status()).as(second.text()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fx.storedWorkspaces)
                .extracting(WorkspaceEntity::getTopicId)
                .containsExactlyInAnyOrder(fx.topicId, secondTopicId);
        assertThat(workspacesWritten)
                .hasSize(2)
                .doesNotHaveDuplicates()
                .containsExactlyElementsOf(
                        fx.storedWorkspaces.stream().map(WorkspaceEntity::getId).toList());
        for (WorkspaceEntity workspace : fx.storedWorkspaces) {
            verify(fx.sessions)
                    .acquireLease(anyLong(), eq(fx.projectId), eq(workspace.getId()));
        }
        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
        assertThat(userMessage(requests.get(0)).text())
                .contains("Workspace: none (not created yet)");
        assertThat(userMessage(requests.get(2)).text())
                .contains("Workspace: none (not created yet)");
    }

    @Test
    void readOnlyToolsWithoutWorkspaceDoNotCreateRowsDirectoriesOrLeases() {
        Fixture fx = new Fixture(tempDir, childExecutor);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            if (rounds.incrementAndGet() == 1) {
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(
                                                            new ModelMessage.ToolCall(
                                                                    "c-read",
                                                                    "read_file",
                                                                    "{\"path\":\"README.md\"}"),
                                                            new ModelMessage.ToolCall(
                                                                    "c-find",
                                                                    "find_files",
                                                                    "{\"glob\":\"**/*.java\"}"),
                                                            new ModelMessage.ToolCall(
                                                                    "c-grep",
                                                                    "grep_search",
                                                                    "{\"pattern\":\"needle\"}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(100, 20, 0, 0));
                            }
                            return reply("Done.");
                        });

        AgentChatService.Outcome outcome = fx.service.runTask(fx.task(), "只读检查");

        assertThat(outcome.status()).as(outcome.text()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fx.storedWorkspaces).isEmpty();
        assertThat(tempDir.resolve(fx.projectId.toString())).doesNotExist();
        verifyNoInteractions(fx.codeAccess);
        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
        verify(fx.sessions, never()).acquireLease(anyLong(), anyLong(), anyLong());
        verify(fx.sessions, never()).release(anyLong(), anyLong());
        List<ModelMessage.ToolResponse> responses =
                requests.getLast().messages().stream()
                        .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                        .map(ModelMessage.ToolResponseMessage.class::cast)
                        .flatMap(message -> message.responses().stream())
                        .toList();
        assertThat(responses).hasSize(3);
        assertThat(responses)
                .allSatisfy(
                        response ->
                                assertThat(response.responseData())
                                        .contains(
                                                "WORKSPACE_NOT_READY",
                                                "Workspace has not been created yet",
                                                "prepare_workspace"));
    }

    @Test
    void readOnlyToolsRunInParallelWithoutTakingWorkspaceLease() throws Exception {
        Fixture fx = new Fixture(tempDir, childExecutor);
        fx.registerWorkspace(11L, fx.topicId);
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        when(fx.codeAccess.readFile(anyLong(), anyString(), anyInt(), anyInt(), anyInt()))
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            return ToolOutput.ok("class App {}\n");
                        });
        when(fx.codeAccess.findFiles(anyLong(), anyString(), anyString(), anyInt()))
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            return ToolOutput.ok("src/App.java");
                        });
        when(fx.codeAccess.grepSearch(
                        anyLong(),
                        eq(fx.projectId),
                        anyLong(),
                        anyString(),
                        anyBoolean(),
                        eq(List.of("src", "README.md")),
                        eq(List.of()),
                        any(),
                        anyBoolean(),
                        any(FileSearchTool.GrepMode.class),
                        anyInt()))
                .thenAnswer(
                        invocation -> {
                            entered.countDown();
                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            return ToolOutput.ok("src/App.java:1:class App {}");
                        });
        AtomicInteger rounds = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation ->
                                rounds.incrementAndGet() == 1
                                        ? new ModelClient.Reply(
                                                    new ModelMessage.AssistantMessage(
                                                            "",
                                                            List.of(
                                                                    new ModelMessage.ToolCall(
                                                                            "c-read",
                                                                            "read_file",
                                                                            "{\"path\":\"App.java\"}"),
                                                                    new ModelMessage.ToolCall(
                                                                            "c-find",
                                                                            "find_files",
                                                                            "{\"glob\":\"**/*.java\"}"),
                                                                    new ModelMessage.ToolCall(
                                                                            "c-grep",
                                                                            "grep_search",
                                                                            "{\"pattern\":\"class\",\"paths\":[\"src\",\"README.md\"]}")),
                                                            null),
                                                    "tool_calls",
                                                    new ModelClient.Usage(100, 20, 0, 0))
                                        : reply("Done."));

        try (var runner = Executors.newSingleThreadExecutor()) {
            Future<AgentChatService.Outcome> future =
                    runner.submit(() -> fx.service.runTask(fx.task(), "并行只读"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(future.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(future.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(RunStatus.SUCCEEDED);
        }

        verify(fx.sessions, never()).acquire(anyLong(), anyLong(), anyLong());
        verify(fx.sessions, never()).acquireLease(anyLong(), anyLong(), anyLong());
        verify(fx.sessions, never()).release(anyLong(), anyLong());
        verify(fx.workspaceMapper, never()).insert(any(WorkspaceEntity.class));
    }

    private static String systemPrompt(ModelClient.Request request) {
        return ((ModelMessage.SystemMessage) request.messages().get(0)).text();
    }

    private static ModelMessage.UserMessage userMessage(ModelClient.Request request) {
        return (ModelMessage.UserMessage) request.messages().get(1);
    }

    private static ModelClient.Reply reply(String text) {
        return new ModelClient.Reply(
                    new ModelMessage.AssistantMessage(text, List.of(), null),
                    "stop",
                    new ModelClient.Usage(100, 20, 0, 0));
    }

    private static ModelClient.Reply toolCall(String id, String name, String argsJson) {
        return new ModelClient.Reply(
                    new ModelMessage.AssistantMessage(
                            "",
                            List.of(new ModelMessage.ToolCall(id, name, argsJson)),
                            null),
                    "tool_calls",
                    new ModelClient.Usage(100, 20, 0, 0));
    }

    private static final class Fixture {
        final Long actorId = TestIds.next();
        final Long projectId = TestIds.next();
        final Long topicId = TestIds.next();
        final Long agentId = TestIds.next();
        final ObjectMapper json = new ObjectMapper();
        final ProjectDirectoryService directories;
        final WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
        final ProjectRepositoryMapper repoMapper = mock(ProjectRepositoryMapper.class);
        final WorkspaceService workspaces;
        final WorkspaceRepositoryService repositories;
        final SandboxCommands sandboxCommands = mock(SandboxCommands.class);
        final SandboxFiles codeAccess = mock(SandboxFiles.class);
        final SandboxSessionManager sessions = mock(SandboxSessionManager.class);
        final ModelClient model = mock(ModelClient.class, CALLS_REAL_METHODS);
        final TopicService topics = mock(TopicService.class);
        final TopicMemoryService topicMemory = mock(TopicMemoryService.class);
        final AgentChatService service;
        final AgentRunService runService;
        final AgentStreamService streams;
        final AtomicReference<AgentRunEntity> rootRun = new AtomicReference<>();
        final AtomicReference<Long> lookupTopic;

        private final List<WorkspaceEntity> storedWorkspaces = new CopyOnWriteArrayList<>();
        private final List<ProjectRepositoryEntity> storedRepos = new CopyOnWriteArrayList<>();

        Fixture(Path tempDir, ExecutorService childExecutor) {
            when(model.contextWindow()).thenReturn(AiModelProperties.DEFAULT_CONTEXT_WINDOW);
            this.directories = new ProjectDirectoryService(tempDir.toString(), tempDir.toString());
            this.lookupTopic = new AtomicReference<>(topicId);
            when(workspaceMapper.selectOne(any()))
                    .thenAnswer(
                            inv ->
                                    storedWorkspaces.stream()
                                            .filter(ws -> lookupTopic.get().equals(ws.getTopicId()))
                                            .findFirst()
                                            .orElse(null));
            when(workspaceMapper.insert(any(WorkspaceEntity.class)))
                    .thenAnswer(
                            inv -> {
                                WorkspaceEntity workspace = inv.getArgument(0);
                                if (workspace.getId() == null) {
                                    workspace.setId(TestIds.next());
                                }
                                storedWorkspaces.add(workspace);
                                return 1;
                            });
            when(workspaceMapper.selectById(any()))
                    .thenAnswer(
                            inv -> {
                                Long id = inv.getArgument(0);
                                return storedWorkspaces.stream()
                                        .filter(ws -> id.equals(ws.getId()))
                                        .findFirst()
                                        .orElse(null);
                            });
            when(workspaceMapper.selectList(any())).thenAnswer(inv -> List.copyOf(storedWorkspaces));
            when(repoMapper.selectList(any())).thenAnswer(inv -> List.copyOf(storedRepos));

            this.workspaces = new WorkspaceService(workspaceMapper);
            SandboxProperties props = new SandboxProperties();
            props.setWorkspaceMetadataRoot(tempDir.resolve("locks").toString());
            this.repositories =
                    new WorkspaceRepositoryService(
                            directories,
                            repoMapper,
                            mock(GitHubRepositoryService.class),
                            sandboxCommands,
                            new WorkspaceOperationLock(props),
                            json);

            registerTopic(topicId, "开发讨论");
            when(topics.members(actorId, projectId, topicId)).thenReturn(List.of());

            ChatHistoryService history = mock(ChatHistoryService.class);
            when(history.recentMessages(actorId, projectId, topicId, 30)).thenReturn(List.of());

            SkillService skills = mock(SkillService.class);
            when(skills.publishedCatalog(actorId, projectId)).thenReturn(List.of());

            ProjectMemoryService projectMemory = mock(ProjectMemoryService.class);
            when(projectMemory.get(actorId, projectId))
                    .thenReturn(new ProjectMemoryResponse(projectId.toString(), "", LocalDateTime.now()));
            AgentMemoryService agentMemory = mock(AgentMemoryService.class);
            when(agentMemory.view(projectId, agentId)).thenReturn("");

            AgentPlanService plans = TestPlans.empty();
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
                            repositories,
                            FIXED_CLOCK);

            AgentEntity agent = new AgentEntity();
            agent.setId(agentId);
            agent.setProjectId(projectId);
            agent.setName("开发助手");
            agent.setStatus(AgentEntity.STATUS_ACTIVE);
            AgentService agents = mock(AgentService.class);
            when(agents.requireActiveProjectAgent(projectId, agentId)).thenReturn(agent);

            this.runService = mock(AgentRunService.class);
            when(runService.startRoot(any(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer(
                            inv -> {
                                AgentRunEntity run = new AgentRunEntity();
                                run.setId(TestIds.next());
                                run.setAgentId(inv.getArgument(0));
                                run.setProjectId(inv.getArgument(1));
                                run.setTopicId(inv.getArgument(2));
                                run.setStatus(RunStatus.RUNNING);
                                rootRun.set(run);
                                return run;
                            });
            when(runService.startChild(any(), any(), any()))
                    .thenAnswer(
                            inv -> {
                                AgentRunEntity parent = inv.getArgument(0);
                                AgentRunEntity child = new AgentRunEntity();
                                child.setId(TestIds.next());
                                child.setParentRunId(parent.getId());
                                child.setAgentId(parent.getAgentId());
                                child.setProjectId(parent.getProjectId());
                                child.setTopicId(parent.getTopicId());
                                child.setWorkspaceId(inv.getArgument(2));
                                child.setStatus(RunStatus.RUNNING);
                                return child;
                            });
            doAnswer(
                            inv -> {
                                AgentRunEntity run = inv.getArgument(0);
                                run.setStatus(inv.getArgument(1));
                                run.setResult(inv.getArgument(2));
                                run.setRounds(inv.getArgument(3));
                                return null;
                            })
                    .when(runService)
                    .finish(any(), any(), any(), anyInt());
            doAnswer(
                            inv -> {
                                AgentRunEntity run = inv.getArgument(0);
                                run.setStatus(inv.getArgument(1));
                                run.setResult(inv.getArgument(2));
                                run.setRounds(inv.getArgument(3));
                                return null;
                            })
                    .when(runService)
                    .finishRoot(any(), any(), any(), anyInt());

            this.streams = mock(AgentStreamService.class);
            when(streams.sink(any())).thenReturn(RunStreamSink.NONE);

            when(model.modelName()).thenReturn("test-model");
            AgentLoop loop = new AgentLoop(model, HarnessMetrics.noop(), 10, 4, Duration.ofSeconds(15));

            McpToolCallbacks mcp = mock(McpToolCallbacks.class);
            when(mcp.forRun(any(), any(), any())).thenReturn(List.of());

            this.service =
                    qg.qgent.harness.runtime.AgentChatFixtures.create(
                            new GitHubCapability(sandboxCommands, mock(GitHubRepositoryService.class)),
                            sandboxCommands,
                            workspaces,
                            repositories,
                            loop,
                            json,
                            briefing,
                            skills,
                            history,
                            mock(MessageService.class),
                            runService,
                            streams,
                            sessions,
                            codeAccess,
                            mock(AttachmentService.class),
                            projectMemory,
                            topicMemory,
                            agentMemory,
                            agents,
                            mock(AgentApplicationService.class),
                            mock(ProjectAccessService.class),
                            mcp,
                            childExecutor,
                            4,
                            HarnessMetrics.noop(),
                            plans);
        }

        AgentChatService.TaskRun task() {
            return AgentChatService.TaskRun.forTask(agentId, projectId, topicId, actorId, false);
        }

        WorkspaceEntity registerWorkspace(Long id, Long topicId) {
            WorkspaceEntity ws = new WorkspaceEntity();
            ws.setId(id);
            ws.setProjectId(projectId);
            ws.setTopicId(topicId);
            ws.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            ws.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            storedWorkspaces.add(ws);
            return ws;
        }

        void registerImportedRepo(Long providerRepoId, String fullName) {
            ProjectRepositoryEntity repo = new ProjectRepositoryEntity();
            repo.setProjectId(projectId);
            repo.setProviderRepositoryId(providerRepoId);
            repo.setFullName(fullName);
            repo.setDefaultBranch("main");
            storedRepos.add(repo);
        }

        void createPreparedWorktree(
                WorkspaceEntity ws,
                Long providerRepoId,
                String fullName,
                String branch,
                String sha)
                throws IOException {
            String dir = WorkspaceService.directoryName(ws);
            Path worktree = directories.worktree(projectId, dir, providerRepoId);
            Files.createDirectories(worktree);
            Path bareGit = directories.repositoryGit(projectId, providerRepoId);
            Path metadata = bareGit.resolve("worktrees").resolve(dir + "-" + providerRepoId);
            Files.createDirectories(metadata);
            Files.writeString(metadata.resolve("commondir"), "../..\n");
            Files.writeString(metadata.resolve("HEAD"), "ref: refs/heads/" + branch + "\n");
            Path refFile = bareGit.resolve("refs/heads/" + branch);
            Files.createDirectories(refFile.getParent());
            Files.writeString(refFile, sha + "\n");
            Files.writeString(
                    worktree.resolve(".git"),
                    "gitdir: /qgents/project/.git/"
                            + providerRepoId
                            + ".git/worktrees/"
                            + dir
                            + "-"
                            + providerRepoId
                            + "\n");
            Path stateFile = directories.repositoryState(projectId, dir, providerRepoId);
            Files.createDirectories(stateFile.getParent());
            json.writeValue(
                    stateFile.toFile(),
                    Map.of(
                            "providerRepositoryId",
                            providerRepoId,
                            "name",
                            fullName,
                            "path",
                            providerRepoId.toString(),
                            "baseCommit",
                            sha,
                            "branch",
                            branch,
                            "state",
                            "READY"));
        }

        void registerTopic(Long id, String name) {
            TopicEntity topic = new TopicEntity();
            topic.setId(id);
            topic.setProjectId(projectId);
            topic.setName(name);
            when(topics.requireTopic(projectId, id, actorId)).thenReturn(topic);
            when(topicMemory.read(projectId, id))
                    .thenReturn(new TopicMemoryResponse(projectId.toString(), id.toString(), "", null));
        }
    }
}
