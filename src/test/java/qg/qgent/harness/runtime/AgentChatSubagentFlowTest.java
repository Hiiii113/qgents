package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.dto.ContextMessage;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelFailureException;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.mcp.entity.McpServer;
import qg.qgent.mcp.entity.McpServer.AuthMode;
import qg.qgent.mcp.service.McpOperations;
import qg.qgent.mcp.service.McpOperations.Catalog;
import qg.qgent.mcp.service.McpOperations.CredentialVersion;
import qg.qgent.mcp.service.McpOperations.RunActor;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.sandbox.dto.SandboxExecutionContext;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;


class AgentChatSubagentFlowTest extends AgentChatTestSupport {
    @Test
    void startsChildInBackgroundAndFeedsItsCompletionBackBeforeReplying() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        AtomicReference<String> childSystem = new AtomicReference<>();
        AtomicReference<String> childInput = new AtomicReference<>();
        AtomicReference<List<String>> childToolNames = new AtomicReference<>();
        CountDownLatch childStarted = new CountDownLatch(1),
                releaseChild = new CountDownLatch(1),
                rootFinishedText = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        childToolNames.set(
                                request.tools().stream()
                                        .map(ModelClient.ToolDefinition::name)
                                        .toList());
                        childSystem.set(
                                ((ModelMessage.SystemMessage) request.messages().getFirst()).text());
                        childInput.set(
                                ((ModelMessage.UserMessage) request.messages().get(1)).text());
                        childStarted.countDown();
                        await(releaseChild);
                        return reply("子任务结果");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> {
                            assertThat(text(request.messages().getFirst()))
                                    .contains("<skills>", "published-skill", "适用于测试任务");
                            assertThat(text(request.messages().get(1)))
                                    .doesNotContain("published-skill");
                            assertThat(request.tools())
                                    .extracting(ModelClient.ToolDefinition::name)
                                    .contains(
                                            "read_attachment",
                                            "read_memory",
                                            "write_memory",
                                            "activate_skill",
                                            "save_skill",
                                            "read_file");
                            yield toolCall("start_subagent", "{\"instruction\":\"独立分析接口\"}");
                        }
                        case 2 -> {
                            rootFinishedText.countDown();
                            yield reply("我先继续处理");
                        }
                        default -> {
                            assertThat(request.messages())
                                    .anySatisfy(item ->
                                            assertThat(text(item))
                                                    .contains("<subagent_notification")
                                                    .contains("Subagent")
                                                    .contains("子任务结果"));
                            yield reply("已汇总子任务结果");
                        }
                    };
                });

        var fixture = fixture(model, actor, project, group, message, childExecutor);
        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "请完成工作"));

        assertTrue(childStarted.await(5, TimeUnit.SECONDS));
        assertTrue(rootFinishedText.await(5, TimeUnit.SECONDS));
        assertFalse(
                future.isDone(),
                "root loop must await/receive active child completion before returning");
        releaseChild.countDown();
        future.get(5, TimeUnit.SECONDS);

        assertThat(rootCalls.get()).isEqualTo(3);
        assertThat(childSystem.get())
                .contains("<skills>", "published-skill", "适用于测试任务", "activate_skill")
                .doesNotContain("负责代码评审", "你只评审 Pull Request", "<collaboration>");
        assertThat(childInput.get())
                .contains("# 项目约定", "# 群约定", "# 你的分工", "<environment>", "Source: Subagent delegation")
                .doesNotContain("root-only 群名", "<session>", "<recent_messages>", "published-skill");
        assertThat(childToolNames.get())
                .doesNotContain(
                        "start_subagent",
                        "wait_subagent",
                        "get_subagent_result",
                        "message_subagent",
                        "continue_subagent",
                        "stop_subagent",
                        "cancel_agent")
                .contains("read_attachment", "activate_skill", "save_skill", "read_file");
        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(request -> "已汇总子任务结果".equals(request.content().get("text"))));
    }

    @Test
    void otherTopicsAreReadThroughToolsBoundToTheCurrentRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("已了解"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "后端群最近怎么样？");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        assertThat(prompts.getValue().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains("read_memory", "search_chat_history", "read_chat_message");
    }

    @Test
    void searchesOnlyCurrentHistoryEvenWhenGivenAnotherTopic() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        Long source = TestIds.next();
        ModelClient model = model();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> toolResult = new AtomicReference<>();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (calls.incrementAndGet() == 1) {
                        return toolCall(
                                "search_chat_history",
                                "{\"topicId\":\"" + source + "\",\"query\":\"登录\"}");
                    }
                    toolResult.set(
                            ((ModelMessage.ToolResponseMessage) request.messages().getLast())
                                    .responses()
                                    .getFirst()
                                    .responseData());
                    return reply("当前 Topic没有相关消息");
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        when(fixture.groups().topicAgentIds(source)).thenReturn(List.of(fixture.agentId()));
        when(fixture.history().searchChatHistory(actor, project, group, "登录", null, null, 10))
                .thenReturn(
                        new ChatHistoryService.SearchResult(
                                List.of(),
                                false));

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "后端群最近怎么样？");

        assertThat(toolResult.get())
                .contains("No matching messages")
                .doesNotContain("昨天完成登录联调");
        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(request -> "当前 Topic没有相关消息".equals(request.content().get("text"))));
    }

    @Test
    void resumesTheSameChildConversationWithItsEarlierMessages() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger(), childCalls = new AtomicInteger();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        AtomicReference<List<ModelMessage>> continuedChildHistory = new AtomicReference<>();
        CountDownLatch rootContinued = new CountDownLatch(1);
        CountDownLatch rootWaitingForSupplement = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        int call = childCalls.incrementAndGet();
                        if (call == 1) {
                            await(rootContinued);
                            return reply("首次分析结果");
                        }
                        continuedChildHistory.set(request.messages());
                        await(rootWaitingForSupplement);
                        return reply("补充分析结果");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"分析模块边界\"}");
                        case 2 -> {
                            rootContinued.countDown();
                            yield reply("继续主任务");
                        }
                        case 3 ->
                                toolCall(
                                        "message_subagent",
                                        "{\"runId\":\""
                                                + childRunId.get()
                                                + "\",\"message\":\"再说明具体边界\"}");
                        case 4 -> {
                            rootWaitingForSupplement.countDown();
                            yield reply("等待补充结果");
                        }
                        default -> reply("最终结果已整理");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            child.setWorkspaceId(invocation.getArgument(2));
                            childRunId.set(child.getId());
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "安排并整合"));
        future.get(5, TimeUnit.SECONDS);

        assertThat(childCalls.get()).as("root calls: %s", rootCalls.get()).isEqualTo(2);
        assertThat(continuedChildHistory.get())
                .isNotNull()
                .anySatisfy(item -> assertThat(text(item)).isEqualTo("首次分析结果"))
                .anySatisfy(item -> assertThat(text(item)).contains("再说明具体边界"));
        assertThat(rootCalls.get()).isEqualTo(5);
    }

    @Test
    void continuationWaitsUntilChildCompletionAndReservationArePublished() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger(), childCalls = new AtomicInteger();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        AtomicReference<String> continuationToolResult = new AtomicReference<>();
        CountDownLatch childFinishStarted = new CountDownLatch(1),
                releaseChildFinish = new CountDownLatch(1);
        CountDownLatch rootReachedThirdCall = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        if (childCalls.incrementAndGet() == 1)
                            throw new IllegalStateException("temporary child failure");
                        return reply("续接后的子任务结果");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"先分析\"}");
                        case 2 -> {
                            assertTrue(childFinishStarted.await(5, TimeUnit.SECONDS));
                            yield toolCall(
                                    "message_subagent",
                                    "{\"runId\":\""
                                            + childRunId.get()
                                            + "\",\"message\":\"补充分析\"}");
                        }
                        case 3 -> {
                            continuationToolResult.set(
                                    ((ModelMessage.ToolResponseMessage) request.messages().getLast())
                                            .responses()
                                            .getFirst()
                                            .responseData());
                            rootReachedThirdCall.countDown();
                            yield reply("继续等待子任务");
                        }
                        default -> reply("已整理续接结果");
                    };
                });

        var fixture = fixture(model, actor, project, group, message, childExecutor);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            child.setWorkspaceId(invocation.getArgument(2));
                            childRunId.set(child.getId());
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity run = invocation.getArgument(0);
                            if (run.getParentRunId() != null
                                    && invocation.getArgument(1, RunStatus.class)
                                            == RunStatus.FAILED) {
                                childFinishStarted.countDown();
                                await(releaseChildFinish);
                            }
                            run.setStatus(invocation.getArgument(1, RunStatus.class));
                            run.setResult(invocation.getArgument(2));
                            return null;
                        })
                .when(fixture.runs())
                .finish(
                        any(AgentRunEntity.class),
                        any(RunStatus.class),
                        any(String.class),
                        org.mockito.ArgumentMatchers.anyInt());

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "安排并整合"));
        assertTrue(childFinishStarted.await(5, TimeUnit.SECONDS));
        assertTrue(rootReachedThirdCall.await(5, TimeUnit.SECONDS));
        assertThat(childRunId.get()).isNotNull();
        assertThat(continuationToolResult.get()).contains("SUBAGENT_BUSY", "finishing");
        assertFalse(
                future.isDone(),
                "child remains active until the command and terminal state are settled");

        releaseChildFinish.countDown();
        future.get(5, TimeUnit.SECONDS);

        assertThat(childCalls.get()).isEqualTo(1);
        assertThat(rootCalls.get()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void rootAndConcurrentChildrenShareOneLazyConversationWorkspace() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        var workspacesByRun = new ConcurrentHashMap<Long, Long>();
        CountDownLatch codeCalls = new CountDownLatch(3), releaseCodeCalls = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        boolean hasToolResult =
                                request.messages().getLast() instanceof ModelMessage.ToolResponseMessage;
                        return hasToolResult
                                ? reply("子任务完成")
                                : toolCall(
                                        "write_file",
                                        "{\"path\":\"README.md\",\"content\":\"note\"}");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 ->
                                toolCalls(
                                        new ModelMessage.AssistantMessage.ToolCall("call-1", "start_subagent",
                                                "{\"instruction\":\"分析一\"}"),
                                        new ModelMessage.AssistantMessage.ToolCall("call-2", "start_subagent",
                                                "{\"instruction\":\"分析二\"}"));
                        case 2 ->
                                toolCall(
                                        "write_file",
                                        "{\"path\":\"README.md\",\"content\":\"note\"}");
                        default -> reply("已汇总两个子任务");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        WorkspaceEntity workspace = workspace(project, group);
        when(fixture.workspaces().findByTopic(project, group)).thenReturn(java.util.Optional.empty());
        when(fixture.workspaces().ensureForTopic(project, group)).thenReturn(workspace);
        when(fixture.workspaces().require(project, workspace.getId())).thenReturn(workspace);
        when(fixture.codeAccess().writeFile(any(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    Long runId = SandboxExecutionContext.currentAgentRunId();
                    workspacesByRun.put(runId, invocation.getArgument(0));
                    codeCalls.countDown();
                    await(releaseCodeCalls);
                    return qg.qgent.harness.tool.ToolOutput.ok("Wrote README.md.");
                });

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "并行分析代码"));
        try {
            assertTrue(
                    codeCalls.await(5, TimeUnit.SECONDS),
                    "root and both children should reach the first code tool");
            assertThat(workspacesByRun)
                    .hasSize(3)
                    .allSatisfy((runId, workspaceId) ->
                            assertThat(workspaceId).isEqualTo(workspace.getId()));
        } finally {
            releaseCodeCalls.countDown();
        }
        future.get(5, TimeUnit.SECONDS);

        verify(fixture.sessions(), org.mockito.Mockito.atLeastOnce())
                .acquireLease(fixture.root().getId(), project, workspace.getId());
        verify(fixture.sessions(), org.mockito.Mockito.never())
                .acquire(any(), any(), any());
        verify(fixture.sessions()).release(workspace.getId(), fixture.root().getId());
    }

    @Test
    void rootAndChildKeepIndependentWorkspaceSelections() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        Long rootWorkspaceId = TestIds.next(), childWorkspaceId = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        var locations = new ConcurrentHashMap<Long, CodeLocation>();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        return request.messages().size() == 2
                            ? toolCall(
                                    "write_file",
                                    "{\"path\":\"child/README.md\",\"content\":\"child\"}")
                            : reply("子工作区分析结束");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 ->
                                toolCalls(
                                        new ModelMessage.AssistantMessage.ToolCall("call-1", "use_workspace",
                                                "{\"workspaceId\":\"" + rootWorkspaceId + "\"}"),
                                        new ModelMessage.AssistantMessage.ToolCall("call-3", "start_subagent",
                                                "{\"instruction\":\"使用独立工作区\",\"workspaceId\":\""
                                                        + childWorkspaceId
                                                        + "\"}"));
                        case 2 ->
                                toolCall(
                                        "write_file",
                                        "{\"path\":\"parent/README.md\",\"content\":\"parent\"}");
                        default -> reply("两个工作区已分别完成");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        WorkspaceEntity rootWorkspace = workspace(project, group);
        rootWorkspace.setId(rootWorkspaceId);
        WorkspaceEntity childWorkspace = workspace(project, null);
        childWorkspace.setId(childWorkspaceId);
        when(fixture.workspaces().require(project, rootWorkspaceId)).thenReturn(rootWorkspace);
        when(fixture.workspaces().require(project, childWorkspaceId)).thenReturn(childWorkspace);
        when(fixture.codeAccess().writeFile(any(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    Long runId = SandboxExecutionContext.currentAgentRunId();
                    locations.put(runId, new CodeLocation(invocation.getArgument(0), invocation.getArgument(1)));
                    return qg.qgent.harness.tool.ToolOutput.ok("Wrote file.");
                });

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "分别处理两个工作区");

        assertThat(locations).hasSize(2);
        assertThat(locations.get(fixture.root().getId()))
                .isEqualTo(new CodeLocation(rootWorkspaceId, "parent/README.md"));
        verify(fixture.runs()).startChild(any(), eq("使用独立工作区"), eq(childWorkspaceId));
        verify(fixture.sessions()).acquireLease(fixture.root().getId(), project, rootWorkspaceId);
        verify(fixture.sessions()).acquireLease(fixture.root().getId(), project, childWorkspaceId);
        verify(fixture.sessions(), org.mockito.Mockito.never())
                .acquire(any(), any(), any());
        verify(fixture.sessions()).release(rootWorkspaceId, fixture.root().getId());
        verify(fixture.sessions()).release(childWorkspaceId, fixture.root().getId());
        verify(fixture.workspaces(), never()).create(any());
        assertThat(locations.values()).contains(new CodeLocation(childWorkspaceId, "child/README.md"));
    }

    @Test
    void childFinishingDoesNotReleaseTheWorkspaceItsRootOwns() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        WorkspaceRun run =
                rootRunWaitingForChildThatUsesConversationWorkspace(actor, project, group, message);

        assertThat(run.childCalls().get()).isEqualTo(2);
        verify(run.fixture().sessions(), org.mockito.Mockito.atLeastOnce())
                .acquireLease(run.fixture().root().getId(), project, run.workspace().getId());
        verify(run.fixture().sessions(), org.mockito.Mockito.never())
                .acquire(any(), any(), any());
        verify(run.fixture().sessions(), org.mockito.Mockito.times(1))
                .release(run.workspace().getId(), run.fixture().root().getId());
    }

    @Test
    void successfulRunDoesNotStopItsCommands() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        WorkspaceRun run =
                rootRunWaitingForChildThatUsesConversationWorkspace(actor, project, group, message);

        assertThat(run.fixture().root().getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        verify(run.fixture().sessions())
                .release(run.workspace().getId(), run.fixture().root().getId());
        verify(run.fixture().sessions(), never()).stopExecutionsByAgentRun(any());
    }

    @Test
    void activeChildLimitRejectsAdditionalChildrenWhileFirstRuns() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        CountDownLatch childStarted = new CountDownLatch(1), releaseChild = new CountDownLatch(1);
        AtomicInteger rootCalls = new AtomicInteger();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        childStarted.countDown();
                        try {
                            releaseChild.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        }
                        return reply("唯一子 Agent 已完成");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 ->
                                toolCalls(
                                        new ModelMessage.AssistantMessage.ToolCall("call-1", "start_subagent",
                                                "{\"instruction\":\"先做\"}"),
                                        new ModelMessage.AssistantMessage.ToolCall("call-2", "start_subagent",
                                                "{\"instruction\":\"再做\"}"));
                        default -> reply("继续等待唯一子 Agent");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor, 1);

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(
                                        fixture.event(), fixture.agentId(), "限制同时子 Agent 数"));
        try {
            assertTrue(childStarted.await(5, TimeUnit.SECONDS));
            assertFalse(future.isDone(), "root waits for its accepted child before completing");
            verify(fixture.runs(), org.mockito.Mockito.times(1)).startChild(any(), any(), any());
        } finally {
            releaseChild.countDown();
        }
        future.get(5, TimeUnit.SECONDS);
        verify(fixture.runs(), org.mockito.Mockito.times(1)).startChild(any(), any(), any());
    }

    @Test
    void stoppingOneChildReturnsWhileItFinishesAndLeavesSiblingRunning() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        CopyOnWriteArrayList<Long> childIds = new CopyOnWriteArrayList<>();
        CountDownLatch bothChildrenStarted = new CountDownLatch(2),
                firstChildStopAwaiting = new CountDownLatch(1);
        CountDownLatch releaseFirstStop = new CountDownLatch(1),
                releaseSecond = new CountDownLatch(1);
        CountDownLatch rootContinuedAfterStop = new CountDownLatch(1);
        CopyOnWriteArrayList<List<String>> childToolNames = new CopyOnWriteArrayList<>();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        childToolNames.add(
                                request.tools().stream()
                                        .map(ModelClient.ToolDefinition::name)
                                        .toList());
                        String input =
                                ((ModelMessage.UserMessage) request.messages().get(1)).text();
                        CountDownLatch release =
                                input.contains("停止目标") ? releaseFirstStop : releaseSecond;
                        bothChildrenStarted.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        }
                        return reply("子 Agent 已响应停止");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 ->
                                toolCalls(
                                        new ModelMessage.AssistantMessage.ToolCall("call-1", "start_subagent",
                                                "{\"instruction\":\"停止目标\"}"),
                                        new ModelMessage.AssistantMessage.ToolCall("call-2", "start_subagent",
                                                "{\"instruction\":\"保留目标\"}"));
                        case 2 -> {
                            assertTrue(bothChildrenStarted.await(5, TimeUnit.SECONDS));
                            yield toolCall(
                                    "stop_subagent", "{\"runId\":\"" + childIds.getFirst() + "\"}");
                        }
                        case 3 -> {
                            ModelMessage.ToolResponseMessage response =
                                    (ModelMessage.ToolResponseMessage) request.messages().getLast();
                            assertThat(response.responses().getFirst().responseData())
                                    .contains("stopping");
                            rootContinuedAfterStop.countDown();
                            yield reply("另一个子 Agent 仍在运行");
                        }
                        default -> reply("两个子任务均已结算");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            childIds.add(child.getId());
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            Long runId = invocation.getArgument(0);
                            if (runId.equals(childIds.getFirst())) {
                                firstChildStopAwaiting.countDown();
                                awaitUninterruptibly(releaseFirstStop);
                            }
                            return null;
                        })
                .when(fixture.sessions())
                .stopExecutionsByAgentRun(any());

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "停止一个子任务"));
        try {
            assertTrue(firstChildStopAwaiting.await(5, TimeUnit.SECONDS));
            assertTrue(rootContinuedAfterStop.await(5, TimeUnit.SECONDS));
            assertFalse(
                    future.isDone(),
                    "the main run must wait for the stopped child and its still-active sibling");
            verify(fixture.sessions()).cancelExecutionsByAgentRun(childIds.getFirst());
            verify(fixture.sessions(), never()).cancelExecutionsByAgentRun(childIds.get(1));
            verify(fixture.runs())
                    .requestChildCancellation(fixture.root().getId(), childIds.getFirst());
            verify(fixture.runs(), never())
                    .requestChildCancellation(fixture.root().getId(), childIds.get(1));
        } finally {
            releaseFirstStop.countDown();
            releaseSecond.countDown();
        }
        future.get(30, TimeUnit.SECONDS);
        assertThat(childIds).hasSize(2);
        assertThat(childToolNames)
                .hasSize(2)
                .allSatisfy(names ->
                        assertThat(names)
                                .doesNotContain(
                                        "start_subagent",
                                        "wait_subagent",
                                        "get_subagent_result",
                                        "message_subagent",
                                        "continue_subagent",
                                        "stop_subagent",
                                        "cancel_agent"));
    }

    @Test
    void rootCancellationRequestsChildStopAndReturnsBeforeWorkersFinish() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        AtomicReference<Runnable> cancellationSignal = new AtomicReference<>();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        CountDownLatch childStarted = new CountDownLatch(1),
                commandAwaitStarted = new CountDownLatch(1);
        CountDownLatch releaseCommandAwait = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        childStarted.countDown();
                        try {
                            new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                        }
                        return reply("停止中的子 Agent");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"等待取消\"}");
                        default -> reply("根运行等待子 Agent");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            childRunId.set(child.getId());
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            cancellationSignal.set(invocation.getArgument(1));
                            return null;
                        })
                .when(fixture.runs())
                .registerCancellationSignal(any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            cancellationSignal.get().run();
                            return 1;
                        })
                .when(fixture.runs())
                .cancel(any(), any(), any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            commandAwaitStarted.countDown();
                            awaitUninterruptibly(releaseCommandAwait);
                            return null;
                        })
                .when(fixture.sessions())
                .stopExecutionsByAgentRun(any());

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "准备可取消运行"));
        try {
            assertTrue(childStarted.await(5, TimeUnit.SECONDS));
            var cancelRequest = Executors.newSingleThreadExecutor();
            try {
                var cancelResult =
                        cancelRequest.submit(
                                () -> fixture.runs().cancel(actor, project, group, message));
                assertThat(cancelResult.get(5, TimeUnit.SECONDS)).isEqualTo(1);
            } finally {
                cancelRequest.shutdownNow();
            }
            assertTrue(commandAwaitStarted.await(5, TimeUnit.SECONDS));
            assertFalse(
                    future.isDone(),
                    "root completion waits until child command workers leave the sandbox");
            verify(fixture.sessions()).cancelExecutionsByAgentRun(fixture.root().getId());
            verify(fixture.sessions()).cancelExecutionsByAgentRun(childRunId.get());
            verify(fixture.runs())
                    .requestChildCancellation(fixture.root().getId(), childRunId.get());
        } finally {
            releaseCommandAwait.countDown();
        }
        future.get(5, TimeUnit.SECONDS);
        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void stopDuringSuccessfulChildFinalizationCancelsAndAwaitsItsCommands() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        AtomicReference<AgentRunEntity> childEntity = new AtomicReference<>();
        CountDownLatch childFinishStarted = new CountDownLatch(1),
                releaseChildFinish = new CountDownLatch(1);
        CountDownLatch commandAwaitStarted = new CountDownLatch(1),
                releaseCommandAwait = new CountDownLatch(1);
        CountDownLatch stopResponseReturned = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) return reply("子 Agent 已完成模型工作");
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"完成后停止\"}");
                        case 2 -> {
                            assertTrue(childFinishStarted.await(5, TimeUnit.SECONDS));
                            yield toolCall(
                                    "stop_subagent", "{\"runId\":\"" + childRunId.get() + "\"}");
                        }
                        case 3 -> {
                            ModelMessage.ToolResponseMessage response =
                                    (ModelMessage.ToolResponseMessage) request.messages().getLast();
                            assertThat(response.responses().getFirst().responseData())
                                    .contains("stopping");
                            stopResponseReturned.countDown();
                            yield reply("等待停止中的命令结束");
                        }
                        default -> reply("停止后的结果已整理");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            childRunId.set(child.getId());
                            childEntity.set(child);
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity run = invocation.getArgument(0);
                            RunStatus status = invocation.getArgument(1, RunStatus.class);
                            if (run.getParentRunId() != null && status == RunStatus.SUCCEEDED) {
                                childFinishStarted.countDown();
                                awaitUninterruptibly(releaseChildFinish);
                            }
                            run.setStatus(status);
                            run.setResult(invocation.getArgument(2));
                            int rounds = invocation.getArgument(3);
                            run.setRounds((run.getRounds() == null ? 0 : run.getRounds()) + rounds);
                            return null;
                        })
                .when(fixture.runs())
                .finish(
                        any(AgentRunEntity.class),
                        any(RunStatus.class),
                        any(String.class),
                        org.mockito.ArgumentMatchers.anyInt());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            commandAwaitStarted.countDown();
                            awaitUninterruptibly(releaseCommandAwait);
                            return null;
                        })
                .when(fixture.sessions())
                .stopExecutionsByAgentRun(any());

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "停止结算中的子任务"));
        try {
            assertTrue(stopResponseReturned.await(5, TimeUnit.SECONDS));
            releaseChildFinish.countDown();
            assertTrue(commandAwaitStarted.await(5, TimeUnit.SECONDS));
            assertFalse(
                    future.isDone(),
                    "child reservation stays active until its cancelled commands have exited");
            verify(fixture.sessions()).cancelExecutionsByAgentRun(childRunId.get());
        } finally {
            releaseChildFinish.countDown();
            releaseCommandAwait.countDown();
        }
        future.get(5, TimeUnit.SECONDS);
        assertThat(childEntity.get().getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(childEntity.get().getRounds()).isEqualTo(1);
    }

    @Test
    void rootCancellationAlsoCancelsCommandsOwnedByFinishedChildren() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        AtomicReference<Runnable> cancellationSignal = new AtomicReference<>();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        CountDownLatch rootModelBlocked = new CountDownLatch(1);
        CountDownLatch releaseRootModel = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) return reply("已完成的子任务");
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"先完成子任务\"}");
                        case 2 -> {
                            yield toolCall(
                                    "wait_subagent",
                                    "{\"runId\":\"" + childRunId.get() + "\",\"waitSeconds\":5}");
                        }
                        case 3 -> {
                            rootModelBlocked.countDown();
                            try {
                                releaseRootModel.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException exception) {
                                Thread.currentThread().interrupt();
                            }
                            yield reply("主循环被取消");
                        }
                        default -> reply("已完成");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            childRunId.set(child.getId());
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            cancellationSignal.set(invocation.getArgument(1));
                            return null;
                        })
                .when(fixture.runs())
                .registerCancellationSignal(any(), any());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity run = invocation.getArgument(0);
                            run.setStatus(invocation.getArgument(1, RunStatus.class));
                            run.setResult(invocation.getArgument(2));
                            return null;
                        })
                .when(fixture.runs())
                .finish(
                        any(AgentRunEntity.class),
                        any(RunStatus.class),
                        any(String.class),
                        org.mockito.ArgumentMatchers.anyInt());

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "完成子任务后取消"));
        try {
            assertTrue(rootModelBlocked.await(5, TimeUnit.SECONDS));
            cancellationSignal.get().run();
            verify(fixture.sessions()).cancelExecutionsByAgentRun(childRunId.get());
        } finally {
            releaseRootModel.countDown();
        }
        future.get(5, TimeUnit.SECONDS);
        verify(fixture.runs(), never())
                .requestChildCancellation(fixture.root().getId(), childRunId.get());
    }

    /** 根运行派发一个使用会话 Workspace 的子运行，等它结束再回复；两者都不失败。 */
    private WorkspaceRun rootRunWaitingForChildThatUsesConversationWorkspace(
            Long actor, Long project, Long group, Long message) throws Exception {
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger(), childCalls = new AtomicInteger();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        return childCalls.incrementAndGet() == 1
                                ? toolCall(
                                        "write_file",
                                        "{\"path\":\"README.md\",\"content\":\"child\"}")
                                : reply("子任务完成");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"分析代码\"}");
                        case 2 ->
                                toolCall(
                                        "write_file",
                                        "{\"path\":\"README.md\",\"content\":\"root\"}");
                        case 3 ->
                                toolCall(
                                        "wait_subagent",
                                        "{\"runId\":\""
                                                + childRunId.get()
                                                + "\",\"waitSeconds\":5}");
                        default -> reply("子任务已完成");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        WorkspaceEntity workspace = workspace(project, group);
        when(fixture.workspaces().findByTopic(project, group)).thenReturn(java.util.Optional.empty());
        when(fixture.workspaces().ensureForTopic(project, group)).thenReturn(workspace);
        when(fixture.workspaces().require(project, workspace.getId())).thenReturn(workspace);
        when(fixture.codeAccess().writeFile(any(), anyString(), anyString()))
                .thenReturn(qg.qgent.harness.tool.ToolOutput.ok("Wrote README.md."));
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity child =
                                    run(invocation.getArgument(0), invocation.getArgument(1));
                            childRunId.set(child.getId());
                            return child;
                        })
                .when(fixture.runs())
                .startChild(any(), any(), any());

        rootExecutor
                .submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "并行分析代码"))
                .get(5, TimeUnit.SECONDS);
        return new WorkspaceRun(fixture, workspace, childCalls);
    }

    @Test
    void waitSubagentSchemaLeavesWaitSecondsOptional() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "等待子任务");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        ModelClient.ToolDefinition wait =
                prompts.getValue().tools().stream()
                        .filter(tool -> "wait_subagent".equals(tool.name()))
                        .findFirst()
                        .orElseThrow();
        JsonNode schema = wait.inputSchema();
        assertThat(schema.path("properties").has("waitSeconds")).isTrue();
        assertThat(schema.path("required").toString()).doesNotContain("waitSeconds");
    }
}
