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


class AgentChatServiceTest extends AgentChatTestSupport {
    @Test
    void rootPromptCarriesAttachmentReferencesWithoutLoadingContentOrMedia() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("已收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        when(fixture.history().recentMessages(actor, project, group, 30))
                .thenReturn(
                        List.of(
                                new ContextMessage(
                                        null,
                                        null,
                                        1L,
                                        "IMAGE",
                                        "USER",
                                        "1",
                                        "",
                                        "9",
                                        "photo.png",
                                        "image/png",
                                        2048L)));

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "看看图片");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        ModelMessage.UserMessage first =
                (ModelMessage.UserMessage) prompts.getValue().messages().get(1);
        assertThat(first.images()).isEmpty();
        assertThat(first.text())
                .contains("[1] USER 1: [image photo.png, attachment ID 9, image/png, 2048 bytes]")
                .doesNotContain("attachmentId");
        verify(fixture.attachments(), never()).readImage(any(), any(), any());
        verify(fixture.attachments(), never())
                .readTextChunk(any(), any(), any(), anyLong(), anyInt());
    }

    @Test
    void runAndReplyBelongToTheMentionedAgent() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        Long agent = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("已收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), agent, "你好");

        verify(fixture.runs())
                .startRoot(agent, project, group, message, actor, "你好", null);
        verify(fixture.messages()).sendAsAgent(eq(agent), eq(group), any());
    }

    @Test
    void runTaskExecutesWithoutPostingChatMessageAndReturnsMetrics() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            java.util.function.Consumer<String> delta = invocation.getArgument(1);
                            delta.accept("评测回复");
                            return new ModelClient.Reply(
                                        new ModelMessage.AssistantMessage("评测回复", List.of(), null),
                                        "stop",
                                        new ModelClient.Usage(80, 15, 40, 0));
                        });
        var fixture = fixture(model, actor, project, group, null, childExecutor);

        AgentChatService.Outcome outcome =
                fixture.service()
                        .runTask(
                                AgentChatService.TaskRun.forTask(
                                        fixture.agentId(), project, group, actor, false),
                                "检查状态");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.text()).isEqualTo("评测回复");
        assertThat(outcome.rounds()).isEqualTo(1);
        assertThat(outcome.metrics().promptTokens()).isEqualTo(80);
        assertThat(outcome.metrics().completionTokens()).isEqualTo(15);
        assertThat(outcome.metrics().cachedTokens()).isEqualTo(40);
        verify(fixture.runs())
                .startRoot(fixture.agentId(), project, group, null, actor, "检查状态", null);
        verify(fixture.messages(), never()).sendAsAgent(anyLong(), anyLong(), any());
        verify(fixture.messages(), never()).replyInConversation(anyLong(), anyLong(), any());
    }

    @Test
    void finalizationLogIncludesCacheHitRateForRunsWithAndWithoutUsage() {
        Logger logger = (Logger) LoggerFactory.getLogger(AgentChatService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
            ModelClient model = model();
            when(model.streamAttempt(any(), any(), any()))
                    .thenAnswer(
                            invocation -> {
                                java.util.function.Consumer<String> delta = invocation.getArgument(1);
                                delta.accept("有用量");
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage("有用量", List.of(), null),
                                            "stop",
                                            new ModelClient.Usage(80, 15, 40, 0));
                            });
            var used = fixture(model, actor, project, group, null, childExecutor);
            used.service()
                    .runTask(
                            AgentChatService.TaskRun.forTask(
                                    used.agentId(), project, group, actor, false),
                            "统计缓存命中");

            ModelClient failingModel = model();
            when(failingModel.streamAttempt(any(), any(), any()))
                    .thenThrow(new IllegalStateException("模型不可用"));
            Long failedActor = TestIds.next(),
                    failedProject = TestIds.next(),
                    failedTopic = TestIds.next();
            var failed =
                    fixture(
                            failingModel,
                            failedActor,
                            failedProject,
                            failedTopic,
                            null,
                            childExecutor);
            failed.service()
                    .runTask(
                            AgentChatService.TaskRun.forTask(
                                    failed.agentId(), failedProject, failedTopic, failedActor, false),
                            "没有用量");

            List<String> finalized =
                    appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(finalized)
                    .filteredOn(message -> message.contains("runId=" + used.root().getId()))
                    .singleElement()
                    .satisfies(
                            message ->
                                    assertThat(message)
                                            .contains(
                                                    "status=SUCCEEDED",
                                                    "promptTokens=80",
                                                    "cachedTokens=40",
                                                    "cacheHitRate=0.5"));
            assertThat(finalized)
                    .filteredOn(message -> message.contains("runId=" + failed.root().getId()))
                    .singleElement()
                    .satisfies(
                            message ->
                                    assertThat(message)
                                            .contains(
                                                    "status=FAILED",
                                                    "promptTokens=0",
                                                    "cachedTokens=0",
                                                    "cacheHitRate=0.0"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void directMessageRunRepliesIntoTheConversationWithoutTopicMemoryOrSharedMemoryWrites() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                conversation = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("在私聊里回复"));
        var fixture = fixture(model, actor, project, conversation, message, childExecutor);

        fixture.service()
                .replyToDirectMessage(
                        new DirectMessageSentEvent(
                                actor, project, conversation, message, fixture.agentId(), null),
                        "你好");

        verify(fixture.messages())
                .replyInConversation(eq(fixture.agentId()), eq(conversation), any());
        verify(fixture.messages(), never()).sendAsAgent(anyLong(), anyLong(), any());
        verify(fixture.groupMemory(), never()).read(any(), any());

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        ModelClient.Request request = prompts.getValue();
        assertThat(request.messages()).hasSize(2);
        assertThat(text(request.messages().getFirst()))
                .contains("direct chat", "Direct chats have no Topic memory")
                .doesNotContain("<collaboration>");
        assertThat(text(request.messages().get(1)))
                .contains("<session>", "Direct chat", "Source: Direct message")
                .doesNotContain("<topic_memory>", "Topic:");
        assertThat(request.tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains("read_memory", "edit_memory", "write_memory");
    }

    @Test
    void promptAndToolsCarryTheAgentsOwnPrivateMemory() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("已记住"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        when(fixture.agentMemories().view(project, fixture.agentId())).thenReturn("# 你负责后端接口");

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "记住分工");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        ModelClient.Request request = prompts.getValue();
        assertThat(request.messages())
                .anySatisfy(item -> assertThat(text(item)).contains("# 你负责后端接口"));
        assertThat(request.tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains("read_memory", "edit_memory", "write_memory");
    }

    @Test
    void promptCarriesTheAgentsOwnNameDescriptionAndPrompt() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "开始评审");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        assertThat(((ModelMessage.SystemMessage) prompts.getValue().messages().getFirst()).text())
                .contains("You are 评审助手", "负责代码评审", "你只评审 Pull Request");
    }

    @Test
    void agentOutsideTheProjectOrNotApprovedDoesNotRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("不应被调用"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        when(fixture.agents().requireActiveProjectAgent(project, fixture.agentId()))
                .thenThrow(
                        new ApiException(
                                HttpStatus.UNPROCESSABLE_ENTITY,
                                "AGENT_NOT_ACTIVE",
                                "Agent 未启用或不属于本项目"));

        assertThatThrownBy(() ->
                        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "你好"))
                .isInstanceOf(ApiException.class);

        verify(fixture.runs(), never()).startRoot(any(), any(), any(), any(), any(), any(), any());
        verify(fixture.messages(), never()).sendAsAgent(any(), any(), any());
        verify(model, never()).streamAttempt(any(), any(), any());
    }

    @Test
    void failedRunReportsItsFailureAndStopsItsCommands() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        // 空白回复让本次运行失败：失败也要按失败文案回复，不能留下静默的空白消息。
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply(""));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "帮我申请一个评审助手");

        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(request -> "模型返回了空回复".equals(request.content().get("text"))));
        // 失败与取消一样要等自己名下的命令停下；成功运行不停（见 successfulRunDoesNotStopItsCommands）。
        verify(fixture.sessions()).stopExecutionsByAgentRun(fixture.root().getId());
        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(fixture.root().getFailureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
    }

    @Test
    void upstreamRateLimitIsRetriedBeforeAnyTextAndThenSucceeds() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenThrow(new ModelFailureException(
                                    FailureCode.UPSTREAM_RATE_LIMITED,
                                    new IllegalStateException("429")))
                .thenReturn(reply("限流恢复后的答复"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "你好");

        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(
                                request ->
                                        "限流恢复后的答复"
                                                .equals(request.content().get("text"))));
        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fixture.root().getFailureCode()).isNull();
        verify(model, times(2)).streamAttempt(any(), any(), any());
    }

    @Test
    void exhaustedUpstreamRetryPersistsFailureCodeOnTheFailedRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenThrow(new ModelFailureException(
                                    FailureCode.UPSTREAM_RATE_LIMITED,
                                    new IllegalStateException("429")));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "你好");

        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(
                                request ->
                                        "模型服务限流，请稍后重试"
                                                .equals(request.content().get("text"))));
        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(fixture.root().getFailureCode())
                .isEqualTo(FailureCode.UPSTREAM_RATE_LIMITED);
        verify(model, times(3)).streamAttempt(any(), any(), any());
        verify(fixture.sessions()).stopExecutionsByAgentRun(fixture.root().getId());
    }

    @Test
    void approvalToolsAndRulesAreOnlyMountedForRealProjectAdmins() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("已了解"));
        var member = fixture(model, actor, project, group, message, childExecutor);

        member.service().replyToMention(member.event(), member.agentId(), "审批一下");

        org.mockito.ArgumentCaptor<ModelClient.Request> memberPrompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(memberPrompts.capture(), any(), any());
        assertThat(memberPrompts.getValue().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .doesNotContain(
                        "list_pending_agent_applications",
                        "approve_agent_application",
                        "reject_agent_application",
                        "continue_subagent")
                .contains("submit_agent_application", "message_subagent");
        assertThat(text(memberPrompts.getValue().messages().getFirst()))
                .doesNotContain("current requester is a project admin");

        ModelClient adminModel = model();
        Long applicationId = TestIds.next();
        when(adminModel.streamAttempt(any(), any(), any())).thenReturn(
                toolCalls(new ModelMessage.ToolCall("approve", "approve_agent_application",
                        "{\"applicationId\":\"" + applicationId + "\"}")),
                reply("已审批"));
        Long adminActor = TestIds.next(),
                adminProject = TestIds.next(),
                adminTopic = TestIds.next(),
                adminMessage = TestIds.next();
        var admin =
                fixture(
                        adminModel,
                        adminActor,
                        adminProject,
                        adminTopic,
                        adminMessage,
                        childExecutor);
        when(admin.access().isProjectAdmin(adminProject, adminActor)).thenReturn(true);
        var activated = new AgentEntity();
        activated.setId(applicationId);
        activated.setStatus(AgentEntity.STATUS_ACTIVE);
        when(admin.agentApplications().approve(adminActor, adminProject, applicationId)).thenReturn(activated);

        admin.service().replyToMention(admin.event(), admin.agentId(), "同意通过申请 " + applicationId);

        org.mockito.ArgumentCaptor<ModelClient.Request> adminPrompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(adminModel, times(2)).streamAttempt(adminPrompts.capture(), any(), any());
        assertThat(adminPrompts.getValue().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains(
                        "list_pending_agent_applications",
                        "approve_agent_application",
                        "reject_agent_application");
        assertThat(text(adminPrompts.getValue().messages().getFirst()))
                .contains("current requester is a project admin");
        assertThat(adminPrompts.getValue().messages())
                .filteredOn(ModelMessage.ToolResponseMessage.class::isInstance)
                .map(ModelMessage.ToolResponseMessage.class::cast)
                .flatExtracting(ModelMessage.ToolResponseMessage::responses)
                .extracting(ModelMessage.ToolResponse::responseData)
                .anySatisfy(result -> assertThat(result).contains("applicationId=" + applicationId, "status=ACTIVE"));
        assertThat(admin.root().getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void userInputKeepsStableContextFirstAndDoesNotRepeatTheTriggerMessage() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        ContextMessage earlier = new ContextMessage(Long.toString(TestIds.next()), null, 1L, "TEXT", "USER", actor.toString(), "先看历史", null, null, null, null);
        ContextMessage trigger =
                new ContextMessage(message.toString(), null, 2L, "TEXT", "USER", actor.toString(), "检查登录", null, null, null, null);
        when(fixture.history().recentMessages(actor, project, group, 30))
                .thenReturn(List.of(earlier, trigger));

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "检查登录");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).streamAttempt(prompts.capture(), any(), any());
        String input = text(prompts.getValue().messages().get(1));
        assertThat(input)
                .startsWith("<project_memory>")
                .contains("先看历史")
                .contains("Source: Topic mention", "Message ID: " + message)
                .doesNotContain("[2] USER " + actor + ": 检查登录")
                .endsWith("检查登录\n</current_task>");
        assertThat(input.indexOf("<project_memory>")).isLessThan(input.indexOf("<agent_memory>"));
        assertThat(input.indexOf("<agent_memory>")).isLessThan(input.indexOf("<session>"));
        assertThat(input.indexOf("<session>")).isLessThan(input.indexOf("<topic_memory>"));
        assertThat(input.indexOf("<topic_memory>")).isLessThan(input.indexOf("<recent_messages>"));
        assertThat(input.indexOf("<recent_messages>")).isLessThan(input.indexOf("<environment>"));
        assertThat(input.indexOf("<environment>")).isLessThan(input.indexOf("<current_task>"));
    }

    @Test
    void unexpectedLoopFailureSettlesExecutedRoundsAndUsageOnTheFailedRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger calls = new AtomicInteger();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            if (calls.incrementAndGet() == 1) {
                                return new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage(
                                                    "",
                                                    List.of(
                                                            new ModelMessage.AssistantMessage.ToolCall(
                                                                    "call-1",
                                                                    "read_memory",
                                                                    "{\"scope\":\"agent\"}")),
                                                    null),
                                            "tool_calls",
                                            new ModelClient.Usage(80, 15, 40, 0));
                            }
                            throw new IllegalStateException("意外中断");
                        });
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "读记忆");

        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(fixture.root().getFailureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        assertThat(fixture.root().getRounds()).isEqualTo(2);
        assertThat(fixture.root().getPromptTokens()).isEqualTo(80);
        assertThat(fixture.root().getCompletionTokens()).isEqualTo(15);
        assertThat(fixture.root().getCachedTokens()).isEqualTo(40);
        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(
                                request ->
                                        "Agent 执行失败：意外中断"
                                                .equals(request.content().get("text"))));
    }

    @Test
    void refreshesMcpToolsInNextRoundAfterMissingToolInvalidatesCatalog() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request request = invocation.getArgument(0);
                            requests.add(request);
                            if (calls.incrementAndGet() == 1) {
                                ModelClient.ToolDefinition removed =
                                        request.tools().stream()
                                                .filter(
                                                        tool ->
                                                                tool.description()
                                                                        .contains("docs.gone"))
                                                .findFirst()
                                                .orElseThrow();
                                return toolCalls(
                                        new ModelMessage.ToolCall(
                                                "call-gone", removed.name(), "{}"));
                            }
                            return reply("Tool catalog refreshed");
                        });

        McpOperations operations = mock(McpOperations.class);
        McpToolCallbacks mcp = new McpToolCallbacks(operations, new ObjectMapper());
        Fixture fixture =
                fixture(model, actor, project, topic, message, childExecutor, 4, mcp);
        RunActor runActor = new RunActor(project, fixture.agentId(), actor);
        McpServer server =
                new McpServer(
                        TestIds.next(),
                        project,
                        "Docs",
                        "https://docs.example.com/mcp",
                        AuthMode.BEARER,
                        true,
                        null);
        CredentialVersion version = new CredentialVersion(TestIds.next(), 1);
        AtomicLong epoch = new AtomicLong();
        when(operations.catalogEpoch()).thenAnswer(invocation -> epoch.get());
        when(operations.assigned(runActor)).thenReturn(List.of(server));
        when(operations.discover(runActor, server.id()))
                .thenReturn(
                        new Catalog(version, List.of(mcpTool("docs.gone"))),
                        new Catalog(version, List.of(mcpTool("docs.fresh"))));
        when(operations.call(runActor, server.id(), version, "docs.gone", Map.of()))
                .thenAnswer(
                        invocation -> {
                            epoch.set(1);
                            throw new ApiException(
                                    HttpStatus.BAD_GATEWAY,
                                    "MCP_REMOTE_ERROR",
                                    "MCP 服务请求失败");
                        });

        AgentChatService.Outcome outcome =
                fixture.service()
                        .runTask(
                                AgentChatService.TaskRun.forTask(
                                        fixture.agentId(), project, topic, actor, false),
                                "检查 MCP 工具");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(requests).hasSize(2);
        ModelClient.ToolDefinition removed =
                requests.get(0).tools().stream()
                        .filter(tool -> tool.description().contains("docs.gone"))
                        .findFirst()
                        .orElseThrow();
        assertThat(requests.get(0).tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains("read_file", "run_command", removed.name());
        assertThat(requests.get(1).tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains("read_file", "run_command")
                .doesNotContain(removed.name());
        assertThat(requests.get(1).tools())
                .extracting(ModelClient.ToolDefinition::description)
                .anySatisfy(description -> assertThat(description).contains("docs.fresh"))
                .noneSatisfy(description -> assertThat(description).contains("docs.gone"));
    }

    @Test
    void cancelledMentionAndDirectRunDoNotPostChatReply() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                message = TestIds.next();
        ModelClient topicModel = model();
        Fixture topicFixture = fixture(topicModel, actor, project, topic, message, childExecutor);
        AtomicReference<Runnable> topicCancelSignal = new AtomicReference<>();
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            topicCancelSignal.set(invocation.getArgument(1));
                            return null;
                        })
                .when(topicFixture.runs())
                .registerCancellationSignal(eq(topicFixture.root().getId()), any());
        when(topicModel.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            topicCancelSignal.get().run();
                            throw new IllegalStateException("Agent 运行已取消");
                        });

        topicFixture.service().replyToMention(topicFixture.event(), topicFixture.agentId(), "帮我分析");

        assertThat(topicFixture.root().getStatus()).isEqualTo(RunStatus.CANCELLED);
        verify(topicFixture.messages(), never()).sendAsAgent(anyLong(), anyLong(), any());
        verify(topicFixture.messages(), never()).sendAsAgent(anyLong(), anyLong(), anyLong(), any());
        verify(topicFixture.messages(), never()).replyInConversation(anyLong(), anyLong(), any());

        Long dmConversation = TestIds.next(), dmMessage = TestIds.next();
        ModelClient dmModel = model();
        Fixture dmFixture = fixture(dmModel, actor, project, dmConversation, dmMessage, childExecutor);
        AtomicReference<Runnable> dmCancelSignal = new AtomicReference<>();
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            dmCancelSignal.set(invocation.getArgument(1));
                            return null;
                        })
                .when(dmFixture.runs())
                .registerCancellationSignal(eq(dmFixture.root().getId()), any());
        when(dmModel.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            dmCancelSignal.get().run();
                            throw new IllegalStateException("Agent 运行已取消");
                        });
        DirectMessageSentEvent dmEvent =
                new DirectMessageSentEvent(
                        actor, project, dmConversation, dmMessage, dmFixture.agentId(), 1L);

        dmFixture.service().replyToDirectMessage(dmEvent, "私聊分析");

        assertThat(dmFixture.root().getStatus()).isEqualTo(RunStatus.CANCELLED);
        verify(dmFixture.messages(), never()).replyInConversation(anyLong(), anyLong(), any());
        verify(dmFixture.messages(), never()).sendAsAgent(anyLong(), anyLong(), any());
    }
}
