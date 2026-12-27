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


class AgentChatMentionQueueFlowTest extends AgentChatTestSupport {
    @Test
    void mentionsForTheSameTopicAndAgentDoNotRunAtTheSameTime() throws Exception {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstStarted.countDown();
                await(releaseFirst);
            } else {
                secondStarted.countDown();
            }
            return reply("完成");
        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        MessageSentEvent next = new MessageSentEvent(actor, project, topic, TestIds.next(), List.of());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> fixture.service().replyToMention(fixture.event(), fixture.agentId(), "第一条"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            var second = executor.submit(() -> fixture.service().replyToMention(next, fixture.agentId(), "第二条"));
            try {
                assertFalse(secondStarted.await(300, TimeUnit.MILLISECONDS));
            } finally {
                releaseFirst.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void differentTopicOrAgentCanRunWhileAnAgentIsBusy() throws Exception {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        Long otherTopic = TestIds.next(), otherAgent = TestIds.next();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch othersStarted = new CountDownLatch(2);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstStarted.countDown();
                await(releaseFirst);
            } else {
                othersStarted.countDown();
            }
            return reply("完成");
        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        AgentEntity agent = new AgentEntity();
        agent.setId(otherAgent);
        agent.setName("前端 Agent");
        agent.setStatus(AgentEntity.STATUS_ACTIVE);
        when(fixture.agents().requireActiveProjectAgent(project, otherAgent)).thenReturn(agent);
        TopicEntity other = new TopicEntity();
        other.setId(otherTopic);
        other.setProjectId(project);
        other.setName("另一话题");
        when(fixture.groups().requireTopic(project, otherTopic, actor)).thenReturn(other);
        when(fixture.history().recentMessages(actor, project, otherTopic, 30)).thenReturn(List.of());
        MessageSentEvent otherEvent = new MessageSentEvent(actor, project, otherTopic, TestIds.next(), List.of());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> fixture.service().replyToMention(fixture.event(), fixture.agentId(), "第一条"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            var second = executor.submit(() -> fixture.service().replyToMention(fixture.event(), otherAgent, "第二条"));
            var third = executor.submit(() -> fixture.service().replyToMention(otherEvent, fixture.agentId(), "第三条"));
            try {
                assertTrue(othersStarted.await(5, TimeUnit.SECONDS));
            } finally {
                releaseFirst.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            third.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void sameSenderMentionsWaitForToolsAndAreConsumedOnceInSequenceOrder()
            throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next();
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean toolInterrupted =
                new java.util.concurrent.atomic.AtomicBoolean();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            if (modelCalls.incrementAndGet() == 1) {
                                return toolCall("search_chat_history", "{\"query\":\"登录\"}");
                            }
                            return reply("已按补充要求完成登录接口");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.history().searchChatHistory(actor, project, topic, "登录", null, null, 10))
                .thenAnswer(
                        invocation -> {
                            toolStarted.countDown();
                            await(releaseTool);
                            toolInterrupted.set(Thread.currentThread().isInterrupted());
                            return new ChatHistoryService.SearchResult(List.of(), false);
                        });
        MessageSentEvent laterSeq =
                new MessageSentEvent(actor, project, topic, TestIds.next(), 12L, List.of());
        MessageSentEvent earlierSeq =
                new MessageSentEvent(actor, project, topic, TestIds.next(), 11L, List.of());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var running =
                    executor.submit(
                            () ->
                                    fixture.service()
                                            .replyToMention(
                                                    fixture.event(), fixture.agentId(), "先实现登录接口"));
            assertTrue(toolStarted.await(5, TimeUnit.SECONDS));

            // 刻意乱序投递（先 12 后 11），验证按消息 sequenceNo 排序并在工具完成后一次消费。
            fixture.service().replyToMention(laterSeq, fixture.agentId(), "顺便加审计日志");
            fixture.service().replyToMention(earlierSeq, fixture.agentId(), "错误码改成 401");
            // 同一消息重复投递只消费一次。
            fixture.service().replyToMention(earlierSeq, fixture.agentId(), "错误码改成 401");

            assertThat(modelCalls.get()).isEqualTo(1);
            releaseTool.countDown();
            running.get(5, TimeUnit.SECONDS);
        }

        assertFalse(toolInterrupted.get());
        assertThat(requests).hasSize(2);
        verify(fixture.runs(), times(1))
                .startRoot(any(), any(), any(), any(), any(), any(), any());
        List<ModelMessage> secondRoundMessages = requests.get(1).messages();
        List<String> appendedTexts =
                secondRoundMessages.stream()
                        .skip(2)
                        .filter(ModelMessage.UserMessage.class::isInstance)
                        .map(AgentChatServiceTest::text)
                        .toList();
        assertThat(appendedTexts).hasSize(1);
        String appended = appendedTexts.getFirst();
        assertThat(appended)
                .contains("<appended_mentions source=\"topic_mention\">")
                .contains("[11] USER " + actor + " (message ID " + earlierSeq.messageId() + "): 错误码改成 401")
                .contains("[12] USER " + actor + " (message ID " + laterSeq.messageId() + "): 顺便加审计日志")
                .endsWith("</appended_mentions>");
        assertThat(appended.indexOf("错误码改成 401"))
                .isLessThan(appended.indexOf("顺便加审计日志"));
        assertThat(appended.indexOf("错误码改成 401"))
                .isEqualTo(appended.lastIndexOf("错误码改成 401"));
    }

    @Test
    void adminApprovalIsBatchedWhileDifferentSendersStartSeparateRoots() throws Exception {
        Long admin = TestIds.next(), member = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        Long sendingAgent = TestIds.next();
        var model = model();
        var requests = new CopyOnWriteArrayList<ModelClient.Request>();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.streamAttempt(any(), any(), any())).thenAnswer(invocation -> {
            requests.add(invocation.getArgument(0));
            if (requests.size() == 1) {
                started.countDown();
                await(release);
            }
            return reply("已收到");
        });
        var fixture = fixture(model, admin, project, topic, TestIds.next(), childExecutor);
        when(fixture.access().isProjectAdmin(project, admin)).thenReturn(true);
        var visibleTopic = fixture.groups().requireTopic(project, topic, admin);
        when(fixture.groups().requireTopic(project, topic, member)).thenReturn(visibleTopic);
        var pending = new AgentEntity();
        pending.setId(TestIds.next());
        pending.setStatus(AgentEntity.STATUS_PENDING);
        when(fixture.agentApplications().pendingApplications(admin, project)).thenReturn(List.of(pending));
        var memberMention = new MessageSentEvent(member, project, topic, TestIds.next(), 12L, List.of());
        var agentMention = new MessageSentEvent(admin, project, topic, TestIds.next(), 11L,
            "AGENT", sendingAgent, List.of());
        var confirmation = new MessageSentEvent(admin, project, topic, TestIds.next(), 10L, List.of());
        String approval = "同意通过申请 " + pending.getId();

        var root = rootExecutor.submit(() ->
            fixture.service().replyToMention(fixture.event(), fixture.agentId(), "管理员任务"));
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            fixture.service().replyToMention(memberMention, fixture.agentId(), "成员任务");
            fixture.service().replyToMention(agentMention, fixture.agentId(), "Agent 任务");
            fixture.service().replyToMention(confirmation, fixture.agentId(), approval);
        } finally {
            release.countDown();
        }
        root.get(5, TimeUnit.SECONDS);

        assertThat(requests).hasSize(4);
        assertThat(requests).extracting(request -> text(request.messages().get(1)))
            .satisfiesExactly(
                text -> assertThat(text).contains("管理员任务").doesNotContain("成员任务", "Agent 任务", approval),
                text -> assertThat(text).contains("管理员任务"),
                text -> assertThat(text).contains("Agent 任务"),
                text -> assertThat(text).contains("成员任务"));
        assertThat(requests.get(1).messages().stream()
            .filter(ModelMessage.UserMessage.class::isInstance)
            .map(AgentChatServiceTest::text).toList())
            .anySatisfy(text -> assertThat(text).contains("<appended_mentions", approval));
        verify(fixture.runs(), times(3)).startRoot(any(), any(), any(), any(), any(), any(), any());
        assertThat(requests.getFirst().tools()).extracting(ModelClient.ToolDefinition::name)
            .contains("list_pending_agent_applications");
        for (var request : requests.subList(2, 4)) {
            assertThat(request.tools()).extracting(ModelClient.ToolDefinition::name)
                .doesNotContain("list_pending_agent_applications", "approve_agent_application", "reject_agent_application");
        }
        assertThat(pending.getStatus()).isEqualTo(AgentEntity.STATUS_PENDING);
        verify(fixture.agentApplications(), never()).approve(any(), any(), any());
    }

    @Test
    void mentionArrivingDuringFinalResponseIsConsumedBeforeFinishing() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next();
        CountDownLatch firstModelStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstModel = new CountDownLatch(1);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            if (calls.incrementAndGet() == 1) {
                                firstModelStarted.countDown();
                                await(releaseFirstModel);
                                return reply("初版完成");
                            }
                            return reply("已补充邮箱登录");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        MessageSentEvent followUp =
                new MessageSentEvent(actor, project, topic, TestIds.next(), 20L, List.of());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var running =
                    executor.submit(
                            () ->
                                    fixture.service()
                                            .replyToMention(
                                                    fixture.event(), fixture.agentId(), "实现登录"));
            assertTrue(firstModelStarted.await(5, TimeUnit.SECONDS));
            fixture.service().replyToMention(followUp, fixture.agentId(), "还要支持邮箱登录");
            releaseFirstModel.countDown();
            running.get(5, TimeUnit.SECONDS);
        }

        assertThat(requests).hasSize(2);
        verify(fixture.runs(), times(1))
                .startRoot(any(), any(), any(), any(), any(), any(), any());
        verify(fixture.messages(), times(1))
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(topic),
                        argThat(req -> "已补充邮箱登录".equals(req.content().get("text"))));
    }

    @Test
    void mentionArrivingDuringFinishingStartsFreshIndependentRunExactlyOnce() throws Exception {
        Long actor = TestIds.next(),
                colleague = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next();
        CountDownLatch finishingStarted = new CountDownLatch(1);
        CountDownLatch releaseFinishing = new CountDownLatch(1);
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            int n = modelCalls.incrementAndGet();
                            return reply(n == 1 ? "第一轮完成" : "第二轮完成");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        TopicEntity topicEntity = new TopicEntity();
        topicEntity.setId(topic);
        topicEntity.setProjectId(project);
        topicEntity.setName("登录讨论");
        when(fixture.groups().requireTopic(project, topic, colleague)).thenReturn(topicEntity);
        when(fixture.history().recentMessages(colleague, project, topic, 30))
                .thenReturn(
                        List.of(
                                new ContextMessage(
                                        null, null, 1L, "TEXT", "AGENT", fixture.agentId().toString(), "第一轮完成", null, null, null, null)));
        AtomicInteger rootStarts = new AtomicInteger();
        when(fixture.runs().startRoot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            rootStarts.incrementAndGet();
                            AgentRunEntity entity = new AgentRunEntity();
                            entity.setId(TestIds.next());
                            entity.setProjectId(invocation.getArgument(1));
                            entity.setAgentId(invocation.getArgument(0));
                            entity.setTopicId(invocation.getArgument(2));
                            entity.setTriggerMessageId(invocation.getArgument(3));
                            entity.setCreatedBy(invocation.getArgument(4));
                            entity.setStatus(RunStatus.RUNNING);
                            entity.setRounds(0);
                            entity.setPromptTokens(0L);
                            entity.setCachedTokens(0L);
                            return entity;
                        });
        AtomicInteger finishCalls = new AtomicInteger();
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity run = invocation.getArgument(0);
                            run.setStatus(invocation.getArgument(1, RunStatus.class));
                            run.setResult(invocation.getArgument(2));
                            if (finishCalls.incrementAndGet() == 1) {
                                finishingStarted.countDown();
                                await(releaseFinishing);
                            }
                            return null;
                        })
                .when(fixture.runs())
                .finishRoot(any(), any(), any(), anyInt());

        Long secondMessageId = TestIds.next();
        MessageSentEvent duringFinish =
                new MessageSentEvent(colleague, project, topic, secondMessageId, 25L, List.of());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first =
                    executor.submit(
                            () ->
                                    fixture.service()
                                            .replyToMention(
                                                    fixture.event(), fixture.agentId(), "第一轮任务"));
            assertTrue(finishingStarted.await(5, TimeUnit.SECONDS));
            fixture.service().replyToMention(duringFinish, fixture.agentId(), "再加一个退出接口");
            assertThat(rootStarts.get()).isEqualTo(1);
            releaseFinishing.countDown();
            first.get(5, TimeUnit.SECONDS);
        }

        assertThat(rootStarts.get()).isEqualTo(2);
        assertThat(modelCalls.get()).isEqualTo(2);
        verify(fixture.runs())
                .startRoot(fixture.agentId(), project, topic, secondMessageId, colleague, "再加一个退出接口", null);
        verify(fixture.messages(), times(2)).sendAsAgent(eq(fixture.agentId()), eq(topic), any());
    }

    @Test
    void mentionAfterCompletionStartsFreshIndependentRunWithUpdatedTopicContext() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            return reply(calls.incrementAndGet() == 1 ? "接口设计完成" : "已按设计实现");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "先设计接口");

        when(fixture.history().recentMessages(actor, project, topic, 30))
                .thenReturn(
                        List.of(
                                new ContextMessage(
                                        null, null, 2L, "TEXT", "AGENT", fixture.agentId().toString(), "接口设计完成", null, null, null, null)));
        Long secondMessageId = TestIds.next();
        MessageSentEvent next =
                new MessageSentEvent(actor, project, topic, secondMessageId, 3L, List.of());

        fixture.service().replyToMention(next, fixture.agentId(), "按刚才的设计实现");

        assertThat(requests).hasSize(2);
        verify(fixture.runs(), times(2))
                .startRoot(any(), any(), any(), any(), any(), any(), any());
        verify(fixture.runs())
                .startRoot(fixture.agentId(), project, topic, secondMessageId, actor, "按刚才的设计实现", null);
        String secondPrompt = text(requests.get(1).messages().get(1));
        assertThat(secondPrompt).contains("接口设计完成").contains("按刚才的设计实现");
    }

    @Test
    void queuedMentionSurvivesFailedRunAndStartsNextIndependentRun() throws Exception {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            if (calls.incrementAndGet() == 1) {
                                firstStarted.countDown();
                                await(releaseFirst);
                                throw new IllegalStateException("临时模型异常");
                            }
                            return reply("恢复后完成");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        Long secondMessageId = TestIds.next();
        MessageSentEvent followUp =
                new MessageSentEvent(actor, project, topic, secondMessageId, 9L, List.of());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first =
                    executor.submit(
                            () ->
                                    fixture.service()
                                            .replyToMention(
                                                    fixture.event(), fixture.agentId(), "第一次任务"));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            fixture.service().replyToMention(followUp, fixture.agentId(), "第二次任务");
            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
        }

        verify(fixture.runs(), times(2))
                .startRoot(any(), any(), any(), any(), any(), any(), any());
        verify(fixture.runs())
                .startRoot(fixture.agentId(), project, topic, secondMessageId, actor, "第二次任务", null);
        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(topic),
                        argThat(req -> "恢复后完成".equals(req.content().get("text"))));
    }

    @Test
    void rootAgentCanSendMultipleTopicMessagesWithValidatedDeduplicatedMentions() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                otherAgent = TestIds.next(),
                outsideAgent = TestIds.next();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            int n = calls.incrementAndGet();
                            if (n == 1) {
                                return toolCall(
                                        "send_topic_message",
                                        """
                                        {"text":"登录接口已就绪","mentions":[
                                          {"type":"AGENT","id":"%d"},
                                          {"type":"AGENT","id":"%d"},
                                          {"type":"USER","id":"%d"}
                                        ]}
                                        """
                                                .formatted(otherAgent, otherAgent, actor));
                            }
                            if (n == 2) {
                                return toolCall(
                                        "send_topic_message",
                                        """
                                        {"text":"尝试提及非成员","mentions":[{"type":"AGENT","id":"%d"}]}
                                        """
                                                .formatted(outsideAgent));
                            }
                            if (n == 3) {
                                return toolCall(
                                        "send_topic_message",
                                        """
                                        {"text":"补充说明：无需回复"}
                                        """);
                            }
                            return reply("全部完成");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.groups().members(actor, project, topic))
                .thenReturn(
                        List.of(
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        actor.toString(), "产品经理", null, null, "USER", null),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        fixture.agentId().toString(), "后端 Agent", null, null, "AGENT", "后端"),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        otherAgent.toString(), "前端 Agent", null, null, "AGENT", "前端")));
        List<MessageSendRequest> sentToolMessages = new CopyOnWriteArrayList<>();
        when(fixture.messages().sendAsAgent(eq(fixture.agentId()), eq(topic), eq(actor), any()))
                .thenAnswer(
                        invocation -> {
                            MessageSendRequest req = invocation.getArgument(3);
                            sentToolMessages.add(req);
                            return new qg.qgent.chat.dto.MessageResponse(
                                    String.valueOf(TestIds.next()), topic.toString(), (long) sentToolMessages.size(),
                                    null, null, null, null, null, null, null, null, null);
                        });

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "开始开发登录");

        assertThat(sentToolMessages).hasSize(2);
        assertThat(sentToolMessages.get(0).content()).containsEntry("text", "登录接口已就绪");
        assertThat(sentToolMessages.get(0).mentions())
                .extracting(m -> m.type() + ":" + m.id())
                .containsExactly("AGENT:" + otherAgent, "USER:" + actor);
        assertThat(sentToolMessages.get(1).content()).containsEntry("text", "补充说明：无需回复");
        assertThat(sentToolMessages.get(1).mentions()).isEmpty();
        // 第二次调用尝试提及非成员，工具应返回错误给模型且不发消息
        ModelMessage.ToolResponseMessage secondToolResponse =
                (ModelMessage.ToolResponseMessage) requests.get(2).messages().getLast();
        assertThat(secondToolResponse.responses().getFirst().responseData())
                .contains("MENTION_NOT_IN_TOPIC");
    }

    @Test
    void agentToAgentHandoffsRunAsIndependentRootsWithoutAdminPrivilegesOverTwentyRounds()
            throws Exception {
        Long adminUser = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next();
        Long frontendAgent = TestIds.next();
        AtomicInteger handoffCount = new AtomicInteger();
        int targetHandoffs = 22;
        CountDownLatch finishedAll = new CountDownLatch(1);
        List<ModelClient.Request> frontendRequests = new CopyOnWriteArrayList<>();
        ModelClient model = model();
        var fixture = fixture(model, adminUser, project, topic, TestIds.next(), childExecutor);
        Long backendAgent = fixture.agentId();
        when(fixture.access().isProjectAdmin(project, adminUser)).thenReturn(true);
        AgentEntity fe = new AgentEntity();
        fe.setId(frontendAgent);
        fe.setProjectId(project);
        fe.setName("前端 Agent");
        fe.setDescription("负责前端联调");
        fe.setStatus(AgentEntity.STATUS_ACTIVE);
        when(fixture.agents().requireActiveProjectAgent(project, frontendAgent)).thenReturn(fe);
        when(fixture.groups().members(adminUser, project, topic))
                .thenReturn(
                        List.of(
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        adminUser.toString(), "管理员", null, null, "USER", null),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        backendAgent.toString(), "后端 Agent", null, null, "AGENT", "负责后端"),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        frontendAgent.toString(), "前端 Agent", null, null, "AGENT", "负责前端")));
        when(fixture.groups().topicAgentIds(topic)).thenReturn(List.of(backendAgent, frontendAgent));
        List<AgentRunEntity> startedRoots = new CopyOnWriteArrayList<>();
        when(fixture.runs().startRoot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            AgentRunEntity entity = new AgentRunEntity();
                            entity.setId(TestIds.next());
                            entity.setAgentId(invocation.getArgument(0));
                            entity.setProjectId(invocation.getArgument(1));
                            entity.setTopicId(invocation.getArgument(2));
                            entity.setTriggerMessageId(invocation.getArgument(3));
                            entity.setCreatedBy(invocation.getArgument(4));
                            entity.setStatus(RunStatus.RUNNING);
                            entity.setRounds(0);
                            entity.setPromptTokens(0L);
                            entity.setCachedTokens(0L);
                            startedRoots.add(entity);
                            return entity;
                        });

        Map<Long, qg.qgent.chat.entity.MessageEntity> stored = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong(1);
        qg.qgent.chat.mapper.MessageMapper messageMapper = mock(qg.qgent.chat.mapper.MessageMapper.class);
        when(messageMapper.selectById(anyLong())).thenAnswer(inv -> stored.get(inv.getArgument(0)));
        when(fixture.messages().agentInstruction(any()))
                .thenAnswer(inv -> {
                    qg.qgent.chat.entity.MessageEntity m = inv.getArgument(0);
                    return new ObjectMapper().readTree(m.getContent()).get("text").asText();
                });

        // Start the next handoff only after the sender finishes its root run.
        try (ExecutorService dispatchExecutor = Executors.newSingleThreadExecutor()) {
            var listener =
                    new qg.qgent.harness.integration.MessageSentListener(
                            messageMapper,
                            fixture.service(),
                            fixture.messages(),
                            fixture.groups(),
                            dispatchExecutor);
            when(fixture.messages().sendAsAgent(anyLong(), eq(topic), eq(adminUser), any()))
                    .thenAnswer(
                            invocation -> {
                                Long senderAgentId = invocation.getArgument(0);
                                MessageSendRequest req = invocation.getArgument(3);
                                Long msgId = TestIds.next();
                                long msgSeq = seq.incrementAndGet();
                                qg.qgent.chat.entity.MessageEntity entity =
                                        new qg.qgent.chat.entity.MessageEntity();
                                entity.setId(msgId);
                                entity.setTopicId(topic);
                                entity.setSequenceNo(msgSeq);
                                entity.setSenderType("AGENT");
                                entity.setSenderAgentId(senderAgentId);
                                entity.setContent(new ObjectMapper().writeValueAsString(req.content()));
                                stored.put(msgId, entity);
                                if (req.mentions() != null && !req.mentions().isEmpty()) {
                                    listener.onMessageSent(
                                            new MessageSentEvent(
                                                    adminUser,
                                                    project,
                                                    topic,
                                                    msgId,
                                                    msgSeq,
                                                    "AGENT",
                                                    senderAgentId,
                                                    req.mentions()));
                                }
                                return new qg.qgent.chat.dto.MessageResponse(
                                        msgId.toString(), topic.toString(), msgSeq,
                                        null, null, null, null, null, null, null, null, null);
                            });

            when(model.streamAttempt(any(), any(), any()))
                    .thenAnswer(
                            invocation -> {
                                ModelClient.Request req = invocation.getArgument(0);
                                boolean isFrontend = text(req.messages().getFirst()).contains("前端 Agent");
                                if (isFrontend) frontendRequests.add(req);
                                boolean alreadySentTool =
                                        req.messages().stream()
                                                .anyMatch(ModelMessage.ToolResponseMessage.class::isInstance);
                                if (alreadySentTool) {
                                    return reply("已交接");
                                }
                                int step = handoffCount.incrementAndGet();
                                if (step > targetHandoffs) {
                                    finishedAll.countDown();
                                    return reply("全部交接完成");
                                }
                                Long target = isFrontend ? backendAgent : frontendAgent;
                                return toolCall(
                                        "send_topic_message",
                                        """
                                        {"text":"第 %d 次交接","mentions":[{"type":"AGENT","id":"%d"}]}
                                        """
                                                .formatted(step, target));
                            });

            dispatchExecutor.submit(
                    () -> fixture.service().replyToMention(fixture.event(), backendAgent, "开始联调"));
            assertTrue(finishedAll.await(15, TimeUnit.SECONDS));
        }

        // 超过 20 次交接无人工上限；每次都是独立根运行（parentRunId 为空）
        assertThat(handoffCount.get()).isGreaterThan(20);
        assertThat(startedRoots).hasSizeGreaterThan(20);
        assertThat(startedRoots).allSatisfy(run -> assertThat(run.getParentRunId()).isNull());
        // 由 Agent 提及触发的前端 Agent 即使初始发起人是管理员，也不获得管理员审批工具
        assertThat(frontendRequests).isNotEmpty();
        assertThat(frontendRequests.getFirst().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .doesNotContain("approve_agent_application", "reject_agent_application");
    }

    @Test
    void finalReplyStructuredMentionsRenderMemberNamesAndDeduplicateWithoutTriggeringPlainOrCodeText() {
        Long actor = TestIds.next(),
                pmUser = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                frontendAgent = TestIds.next(),
                outsideAgent = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenReturn(
                        reply(
                                "<@USER:%d> <@AGENT:%d> <@AGENT:%d> <@AGENT:%d> 登录接口已完成，代码 `<@AGENT:%d>` 请验收。"
                                        .formatted(
                                                pmUser,
                                                frontendAgent,
                                                frontendAgent,
                                                outsideAgent,
                                                outsideAgent)));
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.groups().members(actor, project, topic))
                .thenReturn(
                        List.of(
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        pmUser.toString(), "产品经理", null, null, "USER", null),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        fixture.agentId().toString(), "后端 Agent", null, null, "AGENT", "后端"),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        frontendAgent.toString(), "前端 Agent", null, null, "AGENT", "前端")));
        AtomicReference<MessageSendRequest> captured = new AtomicReference<>();
        when(fixture.messages().sendAsAgent(eq(fixture.agentId()), eq(topic), eq(actor), any()))
                .thenAnswer(
                        invocation -> {
                            captured.set(invocation.getArgument(3));
                            return new qg.qgent.chat.dto.MessageResponse(
                                    String.valueOf(TestIds.next()), topic.toString(), 1L,
                                    null, null, null, null, null, null, null, null, null);
                        });

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "完成登录接口");

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().content().get("text"))
                .isEqualTo(
                        "@产品经理 @前端 Agent @前端 Agent <@AGENT:%d> 登录接口已完成，代码 `<@AGENT:%d>` 请验收。"
                                .formatted(outsideAgent, outsideAgent));
        assertThat(captured.get().mentions())
                .extracting(m -> m.type() + ":" + m.id())
                .containsExactly("USER:" + pmUser, "AGENT:" + frontendAgent);
    }

    @Test
    void plainTextFinalReplyDoesNotTriggerMentions() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                frontendAgent = TestIds.next();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any())).thenReturn(reply("@前端 Agent 普通正文不触发"));
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.groups().members(actor, project, topic))
                .thenReturn(
                        List.of(
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        actor.toString(), "产品经理", null, null, "USER", null),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        frontendAgent.toString(), "前端 Agent", null, null, "AGENT", "前端")));

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "同步进度");

        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(topic),
                        argThat(
                                req ->
                                        "@前端 Agent 普通正文不触发".equals(req.content().get("text"))
                                                && (req.mentions() == null
                                                        || req.mentions().isEmpty())));
        verify(fixture.messages(), never())
                .sendAsAgent(eq(fixture.agentId()), eq(topic), eq(actor), any());
    }

    @Test
    void finalReplyMentionTriggersReceiverIndependentlyAndAllowsSenderToRunAgainLater()
            throws Exception {
        Long pmUser = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                frontendAgent = TestIds.next();
        CountDownLatch backendSecondRunFinished = new CountDownLatch(1);
        AtomicInteger backendRuns = new AtomicInteger();
        AtomicInteger frontendRuns = new AtomicInteger();
        ModelClient model = model();
        var fixture = fixture(model, pmUser, project, topic, TestIds.next(), childExecutor);
        Long backendAgent = fixture.agentId();
        AgentEntity fe = new AgentEntity();
        fe.setId(frontendAgent);
        fe.setProjectId(project);
        fe.setName("前端 Agent");
        fe.setDescription("负责前端联调");
        fe.setStatus(AgentEntity.STATUS_ACTIVE);
        when(fixture.agents().requireActiveProjectAgent(project, frontendAgent)).thenReturn(fe);
        when(fixture.groups().members(pmUser, project, topic))
                .thenReturn(
                        List.of(
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        pmUser.toString(), "产品经理", null, null, "USER", null),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        backendAgent.toString(), "后端 Agent", null, null, "AGENT", "后端"),
                                new qg.qgent.chat.dto.TopicMemberResponse(
                                        frontendAgent.toString(), "前端 Agent", null, null, "AGENT", "前端")));
        when(fixture.groups().topicAgentIds(topic)).thenReturn(List.of(backendAgent, frontendAgent));
        List<AgentRunEntity> startedRoots = new CopyOnWriteArrayList<>();
        when(fixture.runs().startRoot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            AgentRunEntity entity = new AgentRunEntity();
                            entity.setId(TestIds.next());
                            entity.setAgentId(invocation.getArgument(0));
                            entity.setProjectId(invocation.getArgument(1));
                            entity.setTopicId(invocation.getArgument(2));
                            entity.setTriggerMessageId(invocation.getArgument(3));
                            entity.setCreatedBy(invocation.getArgument(4));
                            entity.setStatus(RunStatus.RUNNING);
                            entity.setRounds(0);
                            entity.setPromptTokens(0L);
                            entity.setCachedTokens(0L);
                            startedRoots.add(entity);
                            return entity;
                        });

        Map<Long, qg.qgent.chat.entity.MessageEntity> stored = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong(1);
        qg.qgent.chat.mapper.MessageMapper messageMapper =
                mock(qg.qgent.chat.mapper.MessageMapper.class);
        when(messageMapper.selectById(anyLong())).thenAnswer(inv -> stored.get(inv.getArgument(0)));
        when(fixture.messages().agentInstruction(any()))
                .thenAnswer(
                        inv -> {
                            qg.qgent.chat.entity.MessageEntity m = inv.getArgument(0);
                            return new ObjectMapper().readTree(m.getContent()).get("text").asText();
                        });

        List<MessageSendRequest> finalRepliesWithMentions = new CopyOnWriteArrayList<>();
        try (ExecutorService dispatchExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            var listener =
                    new qg.qgent.harness.integration.MessageSentListener(
                            messageMapper,
                            fixture.service(),
                            fixture.messages(),
                            fixture.groups(),
                            dispatchExecutor);
            when(fixture.messages().sendAsAgent(anyLong(), eq(topic), eq(pmUser), any()))
                    .thenAnswer(
                            invocation -> {
                                Long senderAgentId = invocation.getArgument(0);
                                MessageSendRequest req = invocation.getArgument(3);
                                finalRepliesWithMentions.add(req);
                                Long msgId = TestIds.next();
                                long msgSeq = seq.incrementAndGet();
                                qg.qgent.chat.entity.MessageEntity entity =
                                        new qg.qgent.chat.entity.MessageEntity();
                                entity.setId(msgId);
                                entity.setTopicId(topic);
                                entity.setSequenceNo(msgSeq);
                                entity.setSenderType("AGENT");
                                entity.setSenderAgentId(senderAgentId);
                                entity.setContent(
                                        new ObjectMapper().writeValueAsString(req.content()));
                                stored.put(msgId, entity);
                                if (req.mentions() != null && !req.mentions().isEmpty()) {
                                    listener.onMessageSent(
                                            new MessageSentEvent(
                                                    pmUser,
                                                    project,
                                                    topic,
                                                    msgId,
                                                    msgSeq,
                                                    "AGENT",
                                                    senderAgentId,
                                                    req.mentions()));
                                }
                                return new qg.qgent.chat.dto.MessageResponse(
                                        msgId.toString(), topic.toString(), msgSeq,
                                        null, null, null, null, null, null, null, null, null);
                            });

            when(model.streamAttempt(any(), any(), any()))
                    .thenAnswer(
                            invocation -> {
                                ModelClient.Request req = invocation.getArgument(0);
                                boolean isFrontend =
                                        text(req.messages().getFirst()).contains("前端 Agent");
                                if (isFrontend) {
                                    frontendRuns.incrementAndGet();
                                    return reply("<@AGENT:%d> 联调发现 401 缺少 code 字段".formatted(backendAgent));
                                }
                                int run = backendRuns.incrementAndGet();
                                if (run == 1) {
                                    return reply(
                                            "<@USER:%d> <@AGENT:%d> 登录接口完成，请验收并联调"
                                                    .formatted(pmUser, frontendAgent));
                                }
                                backendSecondRunFinished.countDown();
                                return reply("已补上 code 字段");
                            });

            fixture.service().replyToMention(fixture.event(), backendAgent, "实现登录接口");
            assertTrue(backendSecondRunFinished.await(10, TimeUnit.SECONDS));
        }

        assertThat(backendRuns.get()).isEqualTo(2);
        assertThat(frontendRuns.get()).isEqualTo(1);
        assertThat(startedRoots).hasSize(3);
        assertThat(startedRoots).allSatisfy(run -> assertThat(run.getParentRunId()).isNull());
        assertThat(finalRepliesWithMentions).hasSize(2);
        assertThat(finalRepliesWithMentions.getFirst().mentions())
                .extracting(m -> m.type() + ":" + m.id())
                .containsExactly("USER:" + pmUser, "AGENT:" + frontendAgent);
    }

    @Test
    void directMessagesArrivingDuringActiveRunAppendIntoSameRunWithoutStartingSecondRun()
            throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                conversation = TestIds.next(),
                firstMessage = TestIds.next(),
                secondMessage = TestIds.next();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.streamAttempt(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            requests.add(req);
                            if (calls.incrementAndGet() == 1) {
                                firstStarted.countDown();
                                await(releaseFirst);
                                return reply("第一轮先回应");
                            }
                            return reply("已合并第二条私聊并回复");
                        });
        var fixture = fixture(model, actor, project, conversation, firstMessage, childExecutor);
        DirectMessageSentEvent firstEvent =
                new DirectMessageSentEvent(
                        actor, project, conversation, firstMessage, fixture.agentId(), 1L);
        DirectMessageSentEvent secondEvent =
                new DirectMessageSentEvent(
                        actor, project, conversation, secondMessage, fixture.agentId(), 2L);

        Runnable firstWorker = fixture.service().admitDirectMessage(firstEvent, "第一条私聊");
        assertThat(firstWorker).isNotNull();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = executor.submit(firstWorker);
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            Runnable secondWorker = fixture.service().admitDirectMessage(secondEvent, "补充一条私聊");
            assertThat(secondWorker).isNull();
            releaseFirst.countDown();
            running.get(5, TimeUnit.SECONDS);
        }

        verify(fixture.runs(), times(1))
                .startRoot(
                        eq(fixture.agentId()),
                        eq(project),
                        eq(conversation),
                        eq(firstMessage),
                        eq(actor),
                        eq("第一条私聊"),
                        any());
        assertThat(requests).hasSize(2);
        assertThat(
                        requests.get(1).messages().stream()
                                .filter(ModelMessage.UserMessage.class::isInstance)
                                .map(ModelMessage.UserMessage.class::cast)
                                .map(ModelMessage.UserMessage::text)
                                .toList())
                .anySatisfy(
                        content ->
                                assertThat(content)
                                        .contains("<appended_messages source=\"direct_message\">")
                                        .contains("补充一条私聊"));
        verify(fixture.messages(), times(1))
                .replyInConversation(eq(fixture.agentId()), eq(conversation), any());
    }
}
