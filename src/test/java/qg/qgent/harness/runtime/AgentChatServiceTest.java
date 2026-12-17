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
import reactor.core.publisher.Mono;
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
import qg.qgent.sandbox.service.SandboxSession;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

class AgentChatServiceTest {
    private final ExecutorService childExecutor = Executors.newFixedThreadPool(2);
    private final ExecutorService rootExecutor = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopExecutors() {
        childExecutor.shutdownNow();
        rootExecutor.shutdownNow();
    }

    @Test
    void rootPromptCarriesAttachmentReferencesWithoutLoadingContentOrMedia() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any())).thenReturn(reply("已收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        when(fixture.history().recentMessages(actor, project, group, 30))
                .thenReturn(
                        List.of(
                                new ContextMessage(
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
        verify(model).stream(prompts.capture(), any());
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
        when(model.stream(any(), any())).thenReturn(reply("已收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), agent, "你好");

        verify(fixture.runs())
                .startRoot(agent, project, group, message, actor, "你好");
        verify(fixture.messages()).sendAsAgent(eq(agent), eq(group), any());
    }

    @Test
    void mentionsForTheSameTopicAndAgentDoNotRunAtTheSameTime() throws Exception {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.stream(any(), any())).thenAnswer(invocation -> {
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
        when(model.stream(any(), any())).thenAnswer(invocation -> {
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
    void appendedMentionsDuringToolExecutionWaitForToolsAndConsumeOnceInSequenceOrderWithSenders()
            throws Exception {
        Long actor = TestIds.next(),
                colleagueA = TestIds.next(),
                colleagueB = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next();
        CountDownLatch toolStarted = new CountDownLatch(1);
        CountDownLatch releaseTool = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean toolInterrupted =
                new java.util.concurrent.atomic.AtomicBoolean();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger modelCalls = new AtomicInteger();
        ModelClient model = model();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            if (modelCalls.incrementAndGet() == 1) {
                                return toolCall("search_chat_history", "{\"query\":\"登录\"}");
                            }
                            return reply("已按补充要求完成登录接口");
                        });
        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.history().searchChatHistory(actor, project, topic, "登录", 10))
                .thenAnswer(
                        invocation -> {
                            toolStarted.countDown();
                            await(releaseTool);
                            toolInterrupted.set(Thread.currentThread().isInterrupted());
                            return new ChatHistoryService.SearchResult(List.of(), false);
                        });
        MessageSentEvent laterSeq =
                new MessageSentEvent(colleagueB, project, topic, TestIds.next(), 12L, List.of());
        MessageSentEvent earlierSeq =
                new MessageSentEvent(colleagueA, project, topic, TestIds.next(), 11L, List.of());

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
                .startRoot(any(), any(), any(), any(), any(), any());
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
                .contains("[11] USER " + colleagueA + " (message ID " + earlierSeq.messageId() + "): 错误码改成 401")
                .contains("[12] USER " + colleagueB + " (message ID " + laterSeq.messageId() + "): 顺便加审计日志")
                .endsWith("</appended_mentions>");
        assertThat(appended.indexOf("错误码改成 401"))
                .isLessThan(appended.indexOf("顺便加审计日志"));
        assertThat(appended.indexOf("错误码改成 401"))
                .isEqualTo(appended.lastIndexOf("错误码改成 401"));
    }

    @Test
    void mentionArrivingDuringFinalResponseIsConsumedBeforeFinishing() throws Exception {
        Long actor = TestIds.next(),
                colleague = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next();
        CountDownLatch firstModelStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstModel = new CountDownLatch(1);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.stream(any(), any()))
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
                new MessageSentEvent(colleague, project, topic, TestIds.next(), 20L, List.of());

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
                .startRoot(any(), any(), any(), any(), any(), any());
        verify(fixture.messages(), times(1))
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(topic),
                        argThat(req -> "已补充邮箱登录".equals(req.getContent().get("text"))));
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
        when(model.stream(any(), any()))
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
                                        1L, "TEXT", "AGENT", fixture.agentId().toString(), "第一轮完成")));
        AtomicInteger rootStarts = new AtomicInteger();
        when(fixture.runs().startRoot(any(), any(), any(), any(), any(), any()))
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
                .startRoot(fixture.agentId(), project, topic, secondMessageId, colleague, "再加一个退出接口");
        verify(fixture.messages(), times(2)).sendAsAgent(eq(fixture.agentId()), eq(topic), any());
    }

    @Test
    void mentionAfterCompletionStartsFreshIndependentRunWithUpdatedTopicContext() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        ModelClient model = model();
        when(model.stream(any(), any()))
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
                                        2L, "TEXT", "AGENT", fixture.agentId().toString(), "接口设计完成")));
        Long secondMessageId = TestIds.next();
        MessageSentEvent next =
                new MessageSentEvent(actor, project, topic, secondMessageId, 3L, List.of());

        fixture.service().replyToMention(next, fixture.agentId(), "按刚才的设计实现");

        assertThat(requests).hasSize(2);
        verify(fixture.runs(), times(2))
                .startRoot(any(), any(), any(), any(), any(), any());
        verify(fixture.runs())
                .startRoot(fixture.agentId(), project, topic, secondMessageId, actor, "按刚才的设计实现");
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
        when(model.stream(any(), any()))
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
                .startRoot(any(), any(), any(), any(), any(), any());
        verify(fixture.runs())
                .startRoot(fixture.agentId(), project, topic, secondMessageId, actor, "第二次任务");
        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(topic),
                        argThat(req -> "恢复后完成".equals(req.getContent().get("text"))));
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
        when(model.stream(any(), any()))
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
                            var res = new qg.qgent.chat.dto.MessageResponse();
                            res.setId(String.valueOf(TestIds.next()));
                            res.setTopicId(topic.toString());
                            res.setSequence((long) sentToolMessages.size());
                            return res;
                        });

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "开始开发登录");

        assertThat(sentToolMessages).hasSize(2);
        assertThat(sentToolMessages.get(0).getContent()).containsEntry("text", "登录接口已就绪");
        assertThat(sentToolMessages.get(0).getMentions())
                .extracting(m -> m.getType() + ":" + m.getId())
                .containsExactly("AGENT:" + otherAgent, "USER:" + actor);
        assertThat(sentToolMessages.get(1).getContent()).containsEntry("text", "补充说明：无需回复");
        assertThat(sentToolMessages.get(1).getMentions()).isEmpty();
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
        when(fixture.groups().groupAgentIds(topic)).thenReturn(List.of(backendAgent, frontendAgent));
        List<AgentRunEntity> startedRoots = new CopyOnWriteArrayList<>();
        when(fixture.runs().startRoot(any(), any(), any(), any(), any(), any()))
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
                                entity.setContent(new ObjectMapper().writeValueAsString(req.getContent()));
                                stored.put(msgId, entity);
                                if (req.getMentions() != null && !req.getMentions().isEmpty()) {
                                    listener.onMessageSent(
                                            new MessageSentEvent(
                                                    adminUser,
                                                    project,
                                                    topic,
                                                    msgId,
                                                    msgSeq,
                                                    "AGENT",
                                                    senderAgentId,
                                                    req.getMentions()));
                                }
                                var res = new qg.qgent.chat.dto.MessageResponse();
                                res.setId(msgId.toString());
                                res.setTopicId(topic.toString());
                                res.setSequence(msgSeq);
                                return res;
                            });

            when(model.stream(any(), any()))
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
        when(model.stream(any(), any()))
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
                            var res = new qg.qgent.chat.dto.MessageResponse();
                            res.setId(String.valueOf(TestIds.next()));
                            res.setTopicId(topic.toString());
                            res.setSequence(1L);
                            return res;
                        });

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "完成登录接口");

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getContent().get("text"))
                .isEqualTo(
                        "@产品经理 @前端 Agent @前端 Agent <@AGENT:%d> 登录接口已完成，代码 `<@AGENT:%d>` 请验收。"
                                .formatted(outsideAgent, outsideAgent));
        assertThat(captured.get().getMentions())
                .extracting(m -> m.getType() + ":" + m.getId())
                .containsExactly("USER:" + pmUser, "AGENT:" + frontendAgent);
    }

    @Test
    void plainTextFinalReplyDoesNotTriggerMentions() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                frontendAgent = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any())).thenReturn(reply("@前端 Agent 普通正文不触发"));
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
                                        "@前端 Agent 普通正文不触发".equals(req.getContent().get("text"))
                                                && (req.getMentions() == null
                                                        || req.getMentions().isEmpty())));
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
        when(fixture.groups().groupAgentIds(topic)).thenReturn(List.of(backendAgent, frontendAgent));
        List<AgentRunEntity> startedRoots = new CopyOnWriteArrayList<>();
        when(fixture.runs().startRoot(any(), any(), any(), any(), any(), any()))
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
                                        new ObjectMapper().writeValueAsString(req.getContent()));
                                stored.put(msgId, entity);
                                if (req.getMentions() != null && !req.getMentions().isEmpty()) {
                                    listener.onMessageSent(
                                            new MessageSentEvent(
                                                    pmUser,
                                                    project,
                                                    topic,
                                                    msgId,
                                                    msgSeq,
                                                    "AGENT",
                                                    senderAgentId,
                                                    req.getMentions()));
                                }
                                var res = new qg.qgent.chat.dto.MessageResponse();
                                res.setId(msgId.toString());
                                res.setTopicId(topic.toString());
                                res.setSequence(msgSeq);
                                return res;
                            });

            when(model.stream(any(), any()))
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
        assertThat(finalRepliesWithMentions.getFirst().getMentions())
                .extracting(m -> m.getType() + ":" + m.getId())
                .containsExactly("USER:" + pmUser, "AGENT:" + frontendAgent);
    }

    @Test
    void runTaskExecutesWithoutPostingChatMessageAndReturnsMetrics() {
        Long actor = TestIds.next(), project = TestIds.next(), group = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            java.util.function.Consumer<String> delta = invocation.getArgument(1);
                            delta.accept("评测回复");
                            return Mono.just(
                                    new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage("评测回复", List.of(), null),
                                            "stop",
                                            new ModelClient.Usage(80, 15, 40, 0)));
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
                .startRoot(fixture.agentId(), project, group, null, actor, "检查状态");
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
            when(model.stream(any(), any()))
                    .thenAnswer(
                            invocation -> {
                                java.util.function.Consumer<String> delta = invocation.getArgument(1);
                                delta.accept("有用量");
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage("有用量", List.of(), null),
                                                "stop",
                                                new ModelClient.Usage(80, 15, 40, 0)));
                            });
            var used = fixture(model, actor, project, group, null, childExecutor);
            used.service()
                    .runTask(
                            AgentChatService.TaskRun.forTask(
                                    used.agentId(), project, group, actor, false),
                            "统计缓存命中");

            ModelClient failingModel = model();
            when(failingModel.stream(any(), any()))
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
        when(model.stream(any(), any())).thenReturn(reply("在私聊里回复"));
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
        verify(model).stream(prompts.capture(), any());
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
        when(model.stream(any(), any())).thenReturn(reply("已记住"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        when(fixture.agentMemories().view(project, fixture.agentId())).thenReturn("# 你负责后端接口");

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "记住分工");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).stream(prompts.capture(), any());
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
        when(model.stream(any(), any())).thenReturn(reply("收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "开始评审");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).stream(prompts.capture(), any());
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
        when(model.stream(any(), any())).thenReturn(reply("不应被调用"));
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

        verify(fixture.runs(), never()).startRoot(any(), any(), any(), any(), any(), any());
        verify(fixture.messages(), never()).sendAsAgent(any(), any(), any());
        verify(model, never()).stream(any(), any());
    }

    @Test
    void failedRunReportsItsFailureAndStopsItsCommands() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        // 空白回复让本次运行失败：失败也要按失败文案回复，不能留下静默的空白消息。
        when(model.stream(any(), any())).thenReturn(reply(""));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "帮我申请一个评审助手");

        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(request -> "模型返回了空回复".equals(request.getContent().get("text"))));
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
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.error(
                                new ModelFailureException(
                                        FailureCode.UPSTREAM_RATE_LIMITED,
                                        new IllegalStateException("429"))))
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
                                                .equals(request.getContent().get("text"))));
        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(fixture.root().getFailureCode()).isNull();
        verify(model, times(2)).stream(any(), any());
    }

    @Test
    void exhaustedUpstreamRetryPersistsFailureCodeOnTheFailedRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any()))
                .thenReturn(
                        Mono.error(
                                new ModelFailureException(
                                        FailureCode.UPSTREAM_RATE_LIMITED,
                                        new IllegalStateException("429"))));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "你好");

        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(
                                request ->
                                        "模型服务限流，请稍后重试"
                                                .equals(request.getContent().get("text"))));
        assertThat(fixture.root().getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(fixture.root().getFailureCode())
                .isEqualTo(FailureCode.UPSTREAM_RATE_LIMITED);
        verify(model, times(2)).stream(any(), any());
        verify(fixture.sessions()).stopExecutionsByAgentRun(fixture.root().getId());
    }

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
        when(model.stream(any(), any()))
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
                                            "write_memory");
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
                .contains("read_attachment");
        verify(fixture.messages())
                .sendAsAgent(
                        eq(fixture.agentId()),
                        eq(group),
                        argThat(request -> "已汇总子任务结果".equals(request.getContent().get("text"))));
    }

    @Test
    void otherTopicsAreReadThroughToolsBoundToTheCurrentRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any())).thenReturn(reply("已了解"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "后端群最近怎么样？");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).stream(prompts.capture(), any());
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
        when(model.stream(any(), any()))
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
        when(fixture.groups().groupAgentIds(source)).thenReturn(List.of(fixture.agentId()));
        when(fixture.history().searchChatHistory(actor, project, group, "登录", 10))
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
                        argThat(request -> "当前 Topic没有相关消息".equals(request.getContent().get("text"))));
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
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        int call = childCalls.incrementAndGet();
                        if (call == 1) {
                            await(rootContinued);
                            return reply("首次分析结果");
                        }
                        continuedChildHistory.set(request.messages());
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
                        case 4 -> reply("等待补充结果");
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
        when(model.stream(any(), any()))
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
    void rootAndConcurrentChildrenShareOneLazyDefaultWorkspace() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger();
        var workspacesByRun = new ConcurrentHashMap<Long, Long>();
        CountDownLatch codeCalls = new CountDownLatch(3), releaseCodeCalls = new CountDownLatch(1);
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        boolean hasToolResult =
                                request.messages().getLast() instanceof ModelMessage.ToolResponseMessage;
                        return hasToolResult ? reply("子任务完成") : toolCall("read_file", "{\"path\":\"README.md\"}");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 ->
                                toolCalls(
                                        new ModelMessage.AssistantMessage.ToolCall("call-1", "start_subagent",
                                                "{\"instruction\":\"分析一\"}"),
                                        new ModelMessage.AssistantMessage.ToolCall("call-2", "start_subagent",
                                                "{\"instruction\":\"分析二\"}"));
                        case 2 -> toolCall("read_file", "{\"path\":\"README.md\"}");
                        default -> reply("已汇总两个子任务");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        WorkspaceEntity workspace = workspace(project);
        AtomicInteger createCount = new AtomicInteger();
        when(fixture.workspaces().defaultWorkspace(project))
                .thenAnswer(ignored -> {
                    createCount.incrementAndGet();
                    return workspace;
                });
        when(fixture.workspaces().require(project, workspace.getId())).thenReturn(workspace);
        when(fixture.sessions().acquire(any(), eq(project), eq(workspace.getId())))
                .thenAnswer(invocation ->
                        new SandboxSession(
                                invocation.getArgument(0),
                                workspace.getId(),
                                java.util.UUID.randomUUID(),
                                WorkspaceService.storageKey(workspace)));
        when(fixture.codeAccess().readFile(any(), anyString(), anyInt(), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    Long runId = SandboxExecutionContext.currentAgentRunId();
                    workspacesByRun.put(runId, invocation.getArgument(0));
                    codeCalls.countDown();
                    await(releaseCodeCalls);
                    return qg.qgent.harness.tool.ToolOutput.error("TOOL_PATH_INVALID", "File not found");
                });

        var future =
                rootExecutor.submit(() ->
                        fixture.service()
                                .replyToMention(fixture.event(), fixture.agentId(), "并行分析代码"));
        try {
            assertTrue(
                    codeCalls.await(5, TimeUnit.SECONDS),
                    "root and both children should reach the first code tool");
            assertThat(createCount.get()).isEqualTo(1);
            assertThat(workspacesByRun)
                    .hasSize(3)
                    .allSatisfy((runId, workspaceId) ->
                            assertThat(workspaceId).isEqualTo(workspace.getId()));
        } finally {
            releaseCodeCalls.countDown();
        }
        future.get(5, TimeUnit.SECONDS);

        assertThat(createCount.get()).isEqualTo(1);
        verify(fixture.sessions()).acquire(fixture.root().getId(), project, workspace.getId());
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
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        return request.messages().size() == 2
                            ? toolCall("read_file", "{\"path\":\"child/README.md\"}")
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
                        case 2 -> toolCall("read_file", "{\"path\":\"parent/README.md\"}");
                        default -> reply("两个工作区已分别完成");
                    };
                });
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        WorkspaceEntity rootWorkspace = workspace(project);
        rootWorkspace.setId(rootWorkspaceId);
        WorkspaceEntity childWorkspace = workspace(project);
        childWorkspace.setId(childWorkspaceId);
        when(fixture.workspaces().require(project, rootWorkspaceId)).thenReturn(rootWorkspace);
        when(fixture.workspaces().require(project, childWorkspaceId)).thenReturn(childWorkspace);
        when(fixture.sessions().acquire(any(), eq(project), any()))
                .thenAnswer(invocation ->
                        new SandboxSession(
                                invocation.getArgument(0),
                                invocation.getArgument(2),
                                java.util.UUID.randomUUID(),
                                "workspaces/" + java.util.UUID.randomUUID()));
        when(fixture.codeAccess().readFile(any(), anyString(), anyInt(), anyInt(), anyInt()))
                .thenAnswer(invocation -> {
                    Long runId = SandboxExecutionContext.currentAgentRunId();
                    locations.put(runId, new CodeLocation(invocation.getArgument(0), invocation.getArgument(1)));
                    return qg.qgent.harness.tool.ToolOutput.error("TOOL_PATH_INVALID", "File not found");
                });

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "分别处理两个工作区");

        assertThat(locations).hasSize(2);
        assertThat(locations.get(fixture.root().getId()))
                .isEqualTo(new CodeLocation(rootWorkspaceId, "parent/README.md"));
        verify(fixture.runs()).startChild(any(), eq("使用独立工作区"), eq(childWorkspaceId));
        verify(fixture.sessions()).acquire(fixture.root().getId(), project, rootWorkspaceId);
        verify(fixture.sessions()).acquire(fixture.root().getId(), project, childWorkspaceId);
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
                rootRunWaitingForChildThatUsesDefaultWorkspace(actor, project, group, message);

        assertThat(run.childCalls().get()).isEqualTo(2);
        verify(run.fixture().sessions())
                .acquire(run.fixture().root().getId(), project, run.workspace().getId());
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
                rootRunWaitingForChildThatUsesDefaultWorkspace(actor, project, group, message);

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
        when(model.stream(any(), any()))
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
        when(model.stream(any(), any()))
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
        when(model.stream(any(), any()))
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
        when(model.stream(any(), any()))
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
        when(model.stream(any(), any()))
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

    /** 根运行派发一个使用默认 Workspace 的子运行，等它结束再回复；两者都不失败。 */
    private WorkspaceRun rootRunWaitingForChildThatUsesDefaultWorkspace(
            Long actor, Long project, Long group, Long message) throws Exception {
        ModelClient model = model();
        AtomicInteger rootCalls = new AtomicInteger(), childCalls = new AtomicInteger();
        AtomicReference<Long> childRunId = new AtomicReference<>();
        when(model.stream(any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request request = invocation.getArgument(0);
                    if (childPrompt(request)) {
                        return childCalls.incrementAndGet() == 1
                                ? toolCall("read_file", "{\"path\":\"README.md\"}")
                                : reply("子任务完成");
                    }
                    return switch (rootCalls.incrementAndGet()) {
                        case 1 -> toolCall("start_subagent", "{\"instruction\":\"分析代码\"}");
                        case 2 -> toolCall("read_file", "{\"path\":\"README.md\"}");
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
        WorkspaceEntity workspace = workspace(project);
        when(fixture.workspaces().defaultWorkspace(project)).thenReturn(workspace);
        when(fixture.workspaces().require(project, workspace.getId())).thenReturn(workspace);
        when(fixture.sessions().acquire(any(), eq(project), eq(workspace.getId())))
                .thenAnswer(invocation ->
                        new SandboxSession(
                                invocation.getArgument(0),
                                workspace.getId(),
                                java.util.UUID.randomUUID(),
                                WorkspaceService.storageKey(workspace)));
        when(fixture.codeAccess().readFile(any(), anyString(), anyInt(), anyInt(), anyInt()))
                .thenReturn(qg.qgent.harness.tool.ToolOutput.error("TOOL_PATH_INVALID", "File not found"));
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
    void approvalToolsAndRulesAreOnlyMountedForRealProjectAdmins() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any())).thenReturn(reply("已了解"));
        var member = fixture(model, actor, project, group, message, childExecutor);

        member.service().replyToMention(member.event(), member.agentId(), "审批一下");

        org.mockito.ArgumentCaptor<ModelClient.Request> memberPrompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).stream(memberPrompts.capture(), any());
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
        when(adminModel.stream(any(), any())).thenReturn(reply("已审批"));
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

        admin.service().replyToMention(admin.event(), admin.agentId(), "审批一下");

        org.mockito.ArgumentCaptor<ModelClient.Request> adminPrompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(adminModel).stream(adminPrompts.capture(), any());
        assertThat(adminPrompts.getValue().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .contains(
                        "list_pending_agent_applications",
                        "approve_agent_application",
                        "reject_agent_application");
        assertThat(text(adminPrompts.getValue().messages().getFirst()))
                .contains("current requester is a project admin");
    }

    @Test
    void userInputKeepsStableContextFirstAndDoesNotRepeatTheTriggerMessage() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any())).thenReturn(reply("收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);
        ContextMessage earlier = new ContextMessage(1L, "TEXT", "USER", actor.toString(), "先看历史");
        earlier.setId(Long.toString(TestIds.next()));
        ContextMessage trigger =
                new ContextMessage(2L, "TEXT", "USER", actor.toString(), "检查登录");
        trigger.setId(message.toString());
        when(fixture.history().recentMessages(actor, project, group, 30))
                .thenReturn(List.of(earlier, trigger));

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "检查登录");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).stream(prompts.capture(), any());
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
    void waitSubagentSchemaLeavesWaitSecondsOptional() throws Exception {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        when(model.stream(any(), any())).thenReturn(reply("收到"));
        var fixture = fixture(model, actor, project, group, message, childExecutor);

        fixture.service().replyToMention(fixture.event(), fixture.agentId(), "等待子任务");

        org.mockito.ArgumentCaptor<ModelClient.Request> prompts =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(model).stream(prompts.capture(), any());
        ModelClient.ToolDefinition wait =
                prompts.getValue().tools().stream()
                        .filter(tool -> "wait_subagent".equals(tool.name()))
                        .findFirst()
                        .orElseThrow();
        JsonNode schema = new ObjectMapper().readTree(wait.inputSchema());
        assertThat(schema.path("properties").has("waitSeconds")).isTrue();
        assertThat(schema.path("required").toString()).doesNotContain("waitSeconds");
    }

    @Test
    void unexpectedLoopFailureSettlesExecutedRoundsAndUsageOnTheFailedRun() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                group = TestIds.next(),
                message = TestIds.next();
        ModelClient model = model();
        AtomicInteger calls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            if (calls.incrementAndGet() == 1) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.AssistantMessage.ToolCall(
                                                                        "call-1",
                                                                        "read_memory",
                                                                        "{\"scope\":\"agent\"}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(80, 15, 40, 0)));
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
                                                .equals(request.getContent().get("text"))));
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
        when(model.stream(any(), any()))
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

    private Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor) {
        return fixture(model, actor, project, group, message, childExecutor, 4);
    }

    private Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor,
            int maxSubagents) {
        return fixture(
                model,
                actor,
                project,
                group,
                message,
                childExecutor,
                maxSubagents,
                mock(McpToolCallbacks.class));
    }

    private Fixture fixture(
            ModelClient model,
            Long actor,
            Long project,
            Long group,
            Long message,
            ExecutorService childExecutor,
            int maxSubagents,
            McpToolCallbacks mcpCallbacks) {
        AgentLoop loop = new AgentLoop(model, new ObjectMapper(), 12, 4, Duration.ofMinutes(5));
        AgentRunService runs = mock(AgentRunService.class);
        AgentStreamService streams = mock(AgentStreamService.class);
        when(streams.sink(any())).thenReturn(RunStreamSink.NONE);
        MessageService messages = mock(MessageService.class);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        SandboxFiles codeAccess = mock(SandboxFiles.class);
        SandboxSessionManager sessions = mock(SandboxSessionManager.class);
        SkillService skills = mock(SkillService.class);
        ChatHistoryService history = mock(ChatHistoryService.class);
        AttachmentService attachments = mock(AttachmentService.class);
        TopicService groups = mock(TopicService.class);
        Long agentId = TestIds.next();
        when(skills.publishedCatalog(actor, project))
                .thenReturn(
                        List.of(new ContextSkill(TestIds.next(), "published-skill", "适用于测试任务")));
        TopicEntity groupEntity = new TopicEntity();
        groupEntity.setId(group);
        groupEntity.setProjectId(project);
        groupEntity.setName("root-only 群名");
        when(groups.requireTopic(project, group, actor)).thenReturn(groupEntity);
        when(history.recentMessages(actor, project, group, 30)).thenReturn(List.of());
        AgentRunEntity root = new AgentRunEntity();
        root.setId(TestIds.next());
        root.setProjectId(project);
        root.setAgentId(agentId);
        root.setTopicId(group);
        root.setTriggerMessageId(message);
        root.setCreatedBy(actor);
        root.setStatus(RunStatus.RUNNING);
        root.setRounds(0);
        root.setPromptTokens(0L);
        root.setCachedTokens(0L);
        when(runs.startRoot(any(), any(), any(), any(), any(), any())).thenReturn(root);
        when(runs.startChild(any(), any(), any()))
                .thenAnswer(
                        invocation -> run(invocation.getArgument(0), invocation.getArgument(1)));
        when(runs.requestChildCancellation(any(), any())).thenReturn(true);
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity run = invocation.getArgument(0);
                            run.setStatus(invocation.getArgument(1, RunStatus.class));
                            run.setResult(invocation.getArgument(2));
                            return null;
                        })
                .when(runs)
                .finish(
                        any(AgentRunEntity.class),
                        any(RunStatus.class),
                        any(String.class),
                        org.mockito.ArgumentMatchers.anyInt());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            AgentRunEntity run = invocation.getArgument(0);
                            run.setStatus(invocation.getArgument(1, RunStatus.class));
                            run.setResult(invocation.getArgument(2));
                            int rounds = invocation.getArgument(3);
                            run.setRounds((run.getRounds() == null ? 0 : run.getRounds()) + rounds);
                            return null;
                        })
                .when(runs)
                .finishRoot(
                        any(AgentRunEntity.class),
                        any(RunStatus.class),
                        any(String.class),
                        org.mockito.ArgumentMatchers.anyInt());
        var projects = mock(ProjectMapper.class);
        var github =
                new GitHubCapability(
                        mock(SandboxCommands.class), mock(GitHubRepositoryService.class));
        var memories = mock(ProjectMemoryService.class);
        when(memories.get(any(), any()))
                .thenReturn(
                        new ProjectMemoryResponse("1", "# 项目约定", java.time.LocalDateTime.now()));
        var groupMemory = mock(TopicMemoryService.class);
        when(groupMemory.read(any(), any()))
                .thenReturn(new TopicMemoryResponse("1", "2", "# 群约定", null));
        Long replyMessageId = TestIds.next();
        when(messages.sendAsAgent(anyLong(), anyLong(), any()))
                .thenAnswer(invocation -> {
                    var reply = new qg.qgent.chat.dto.MessageResponse();
                    reply.setId(replyMessageId.toString());
                    reply.setTopicId(group.toString());
                    return reply;
                });
        var agentMemories = mock(AgentMemoryService.class);
        when(agentMemories.view(any(), any())).thenReturn("# 你的分工");
        var plans = qg.qgent.support.TestPlans.empty();
        var workspaceRepos = mock(WorkspaceRepositoryService.class);
        BriefingService briefing =
                new BriefingService(
                        groups,
                        history,
                        skills,
                        memories,
                        groupMemory,
                        agentMemories,
                        plans,
                        workspaces,
                        workspaceRepos,
                        java.time.Clock.systemUTC());
        AgentEntity agent = new AgentEntity();
        agent.setId(agentId);
        agent.setProjectId(project);
        agent.setName("评审助手");
        agent.setDescription("负责代码评审");
        agent.setSystemPrompt("你只评审 Pull Request");
        agent.setStatus(AgentEntity.STATUS_ACTIVE);
        AgentService agents = mock(AgentService.class);
        when(agents.requireActiveProjectAgent(project, agentId)).thenReturn(agent);
        var agentApplications = mock(AgentApplicationService.class);
        var access = mock(ProjectAccessService.class);
        var service =
                new AgentChatService(
                        github,
                        mock(SandboxCommands.class),
                        workspaces,
                        workspaceRepos,
                        loop,
                        new ObjectMapper(),
                        briefing,
                        skills,
                        history,
                        messages,
                        runs,
                        streams,
                        sessions,
                        codeAccess,
                        attachments,
                        memories,
                        groupMemory,
                        agentMemories,
                        agents,
                        agentApplications,
                        access,
                        mcpCallbacks,
                        childExecutor,
                        maxSubagents,
                        qg.qgent.harness.metrics.HarnessMetrics.noop(),
                        plans);
        MessageSentEvent event = new MessageSentEvent(actor, project, group, message, List.of());
        return new Fixture(
                service,
                event,
                agentId,
                messages,
                runs,
                root,
                workspaces,
                codeAccess,
                sessions,
                attachments,
                replyMessageId,
                groups,
                history,
                memories,
                groupMemory,
                agentMemories,
                agents,
                agentApplications,
                access,
                skills);
    }

    private AgentRunEntity run(AgentRunEntity parent, String instruction) {
        AgentRunEntity child = new AgentRunEntity();
        child.setId(TestIds.next());
        child.setProjectId(parent.getProjectId());
        child.setTopicId(parent.getTopicId());
        child.setTriggerMessageId(parent.getTriggerMessageId());
        child.setParentRunId(parent.getId());
        child.setCreatedBy(parent.getCreatedBy());
        child.setInstruction(instruction);
        child.setStatus(RunStatus.RUNNING);
        child.setRounds(0);
        return child;
    }

    private ModelClient model() {
        ModelClient model = mock(ModelClient.class);
        when(model.contextWindow()).thenReturn(qg.qgent.harness.model.AiModelProperties.DEFAULT_CONTEXT_WINDOW);
        return model;
    }

    @Test
    void runTaskObservesRolePruningOrderEnvironmentAndNoFabricatedIdsInEval() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                otherAgentId = TestIds.next();

        // 1. Eval run (triggerMessageId == null) with project admin: real actor, no fabricated message ID or sequence.
        ModelClient evalModel = model();
        when(evalModel.modelName()).thenReturn("deepseek-flash");
        when(evalModel.stream(any(), any())).thenReturn(reply("eval done"));
        var evalFixture = fixture(evalModel, actor, project, topic, null, childExecutor);
        when(evalFixture.access().isProjectAdmin(project, actor)).thenReturn(true);
        when(evalFixture.history().recentMessages(actor, project, topic, 30))
                .thenReturn(List.of(new ContextMessage(1L, "TEXT", "USER", actor.toString(), "已有背景")));

        evalFixture
                .service()
                .runTask(
                        AgentChatService.TaskRun.forTask(
                                evalFixture.agentId(), project, topic, actor, false),
                        "评测任务正文");

        org.mockito.ArgumentCaptor<ModelClient.Request> evalCaptor =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(evalModel).stream(evalCaptor.capture(), any());
        ModelClient.Request evalRequest = evalCaptor.getValue();
        assertThat(evalRequest.messages()).hasSize(2);
        assertThat(evalRequest.messages().get(0)).isInstanceOf(ModelMessage.SystemMessage.class);
        assertThat(evalRequest.messages().get(1)).isInstanceOf(ModelMessage.UserMessage.class);
        String evalSystem = text(evalRequest.messages().get(0));
        String evalUser = text(evalRequest.messages().get(1));
        assertThat(evalSystem)
                .contains(
                        "<identity>",
                        "<rules>",
                        "<collaboration>",
                        "<workspace>",
                        "<memory>",
                        "<skills>",
                        "published-skill",
                        "current requester is a project admin",
                        "负责代码评审",
                        "你只评审 Pull Request");
        assertThat(evalUser)
                .contains(
                        "<project_memory>",
                        "<agent_memory>",
                        "<session>",
                        "<topic_memory>",
                        "<recent_messages>",
                        "<environment>",
                        "Model: deepseek-flash",
                        "<current_task>",
                        "Source: Topic task",
                        "Sender: USER " + actor,
                        "评测任务正文")
                .doesNotContain("published-skill", "Message ID:", "Sequence:");

        // 2. Agent-triggered Topic mention when initiating actor is admin: real AGENT sender, no admin privilege.
        ModelClient agentTriggeredModel = model();
        when(agentTriggeredModel.modelName()).thenReturn("deepseek-flash");
        when(agentTriggeredModel.stream(any(), any())).thenReturn(reply("acked"));
        Long triggerMessageId = TestIds.next();
        var agentFixture =
                fixture(agentTriggeredModel, actor, project, topic, triggerMessageId, childExecutor);
        when(agentFixture.access().isProjectAdmin(project, actor)).thenReturn(true);

        agentFixture
                .service()
                .runTask(
                        new AgentChatService.TaskRun(
                                agentFixture.agentId(),
                                project,
                                topic,
                                actor,
                                triggerMessageId,
                                false,
                                true,
                                otherAgentId,
                                9L),
                        "请接手联调");

        org.mockito.ArgumentCaptor<ModelClient.Request> agentCaptor =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(agentTriggeredModel).stream(agentCaptor.capture(), any());
        String agentSystem = text(agentCaptor.getValue().messages().get(0));
        String agentUser = text(agentCaptor.getValue().messages().get(1));
        assertThat(agentSystem).doesNotContain("current requester is a project admin");
        assertThat(agentCaptor.getValue().tools())
                .extracting(ModelClient.ToolDefinition::name)
                .doesNotContain("approve_agent_application", "reject_agent_application");
        assertThat(agentUser)
                .contains(
                        "Source: Topic mention",
                        "Sender: AGENT " + otherAgentId,
                        "Message ID: " + triggerMessageId,
                        "Sequence: 9",
                        "请接手联调");

        // 3. Direct message via runTask: no Topic memory, real DM metadata.
        ModelClient dmModel = model();
        when(dmModel.modelName()).thenReturn("deepseek-flash");
        when(dmModel.stream(any(), any())).thenReturn(reply("dm done"));
        Long dmConversationId = TestIds.next(), dmMessageId = TestIds.next();
        var dmFixture = fixture(dmModel, actor, project, dmConversationId, dmMessageId, childExecutor);

        dmFixture
                .service()
                .runTask(
                        new AgentChatService.TaskRun(
                                dmFixture.agentId(),
                                project,
                                dmConversationId,
                                actor,
                                dmMessageId,
                                true,
                                false,
                                actor,
                                3L),
                        "私聊任务");

        org.mockito.ArgumentCaptor<ModelClient.Request> dmCaptor =
                org.mockito.ArgumentCaptor.forClass(ModelClient.Request.class);
        verify(dmModel).stream(dmCaptor.capture(), any());
        assertThat(text(dmCaptor.getValue().messages().get(0)))
                .contains("Direct chats have no Topic memory")
                .doesNotContain("<collaboration>");
        assertThat(text(dmCaptor.getValue().messages().get(1)))
                .contains(
                        "Source: Direct message",
                        "Sender: USER " + actor,
                        "Message ID: " + dmMessageId,
                        "Sequence: 3",
                        "Model: deepseek-flash",
                        "私聊任务")
                .doesNotContain("<topic_memory>");
        verify(dmFixture.groupMemory(), never()).read(any(), any());
    }

    @Test
    void foldsEarlierSkillResultAt80PercentAndReReadingSkillReturnsUpdatedBody() {
        Long actor = TestIds.next(),
                project = TestIds.next(),
                topic = TestIds.next(),
                skillId = TestIds.next();
        String skillV1 = "# Release Guide v1\n" + "step-detail-".repeat(60);
        String skillV2 = "# Release Guide v2\nUpdated rollback verification steps.";
        AtomicReference<String> currentSkillBody = new AtomicReference<>(skillV1);

        ModelClient model = model();
        when(model.contextWindow()).thenReturn(10_000L);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            requests.add(invocation.getArgument(0));
                            int n = calls.incrementAndGet();
                            if (n == 1) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-skill-1",
                                                                        "activate_skill",
                                                                        "{\"skillId\":\"" + skillId + "\"}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(1_500, 30, 0, 0)));
                            }
                            if (n <= 7) {
                                long prompt = n == 7 ? 8_500L : 2_000L;
                                if (n == 7) {
                                    currentSkillBody.set(skillV2);
                                }
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-mem-" + n,
                                                                        "read_memory",
                                                                        "{\"scope\":\"project\"}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 0, 0)));
                            }
                            if (n == 8) {
                                // Skill result from round 1 has been folded; re-call activate_skill.
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-skill-2",
                                                                        "activate_skill",
                                                                        "{\"skillId\":\"" + skillId + "\"}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(6_000, 20, 0, 0)));
                            }
                            return reply("Followed updated release guide v2");
                        });

        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);
        when(fixture.skills().activateSkill(actor, project, skillId))
                .thenAnswer(
                        invocation -> {
                            SkillEntity entity = new SkillEntity();
                            entity.setId(skillId);
                            entity.setName("release-guide");
                            entity.setContent(currentSkillBody.get());
                            return entity;
                        });

        AgentChatService.Outcome outcome =
                fixture.service()
                        .runTask(
                                AgentChatService.TaskRun.forTask(
                                        fixture.agentId(), project, topic, actor, false),
                                "Execute release checklist");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(requests).hasSize(9);
        // Round 8 request: round 1's activate_skill response was folded like any other tool output,
        // while keeping its toolCallId paired with round 1's assistant tool call.
        List<ModelMessage> round8 = requests.get(7).messages();
        ModelMessage.AssistantMessage round1Assistant = (ModelMessage.AssistantMessage) round8.get(2);
        assertThat(round1Assistant.toolCalls())
                .extracting(ModelMessage.ToolCall::id)
                .containsExactly("call-skill-1");
        ModelMessage.ToolResponse foldedSkill =
                round8.stream()
                        .filter(ModelMessage.ToolResponseMessage.class::isInstance)
                        .map(ModelMessage.ToolResponseMessage.class::cast)
                        .flatMap(msg -> msg.responses().stream())
                        .filter(resp -> "call-skill-1".equals(resp.id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(foldedSkill.responseData())
                .doesNotContain("Release Guide v1")
                .contains("folded");
        // Round 9 request: re-calling activate_skill returned the latest updated v2 body.
        ModelMessage.ToolResponseMessage latestResponses =
                (ModelMessage.ToolResponseMessage) requests.get(8).messages().getLast();
        assertThat(latestResponses.responses().getFirst().id()).isEqualTo("call-skill-2");
        assertThat(latestResponses.responses().getFirst().responseData()).isEqualTo(skillV2);
    }

    @Test
    void compactionStaysInMemoryWithoutWritingMemoryFilesAndRecordsSummaryUsage() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        ModelClient model = model();
        when(model.contextWindow()).thenReturn(10_000L);
        List<ModelClient.Request> requests = new CopyOnWriteArrayList<>();
        AtomicInteger mainCalls = new AtomicInteger();
        when(model.stream(any(), any()))
                .thenAnswer(
                        invocation -> {
                            ModelClient.Request req = invocation.getArgument(0);
                            requests.add(req);
                            if (req.tools().isEmpty()) {
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "## Goal\nFinish audit\n## Constraints\nNo schema changes\n## Progress\nChecked memory\n## Key Decisions\nIn-memory summary only\n## Remaining Work\nReply\n## Critical Context\nDone",
                                                        List.of(),
                                                        null),
                                                "stop",
                                                new ModelClient.Usage(350, 75, 40, 0)));
                            }
                            int n = mainCalls.incrementAndGet();
                            if (n <= 7) {
                                long prompt = n == 7 ? 9_500L : 2_000L;
                                return Mono.just(
                                        new ModelClient.Reply(
                                                new ModelMessage.AssistantMessage(
                                                        "",
                                                        List.of(
                                                                new ModelMessage.ToolCall(
                                                                        "call-mem-" + n,
                                                                        "read_memory",
                                                                        "{\"scope\":\"project\"}")),
                                                        null),
                                                "tool_calls",
                                                new ModelClient.Usage(prompt, 20, 10, 0)));
                            }
                            return Mono.just(
                                    new ModelClient.Reply(
                                            new ModelMessage.AssistantMessage("Audit complete", List.of(), null),
                                            "stop",
                                            new ModelClient.Usage(1_100, 30, 100, 0)));
                        });

        var fixture = fixture(model, actor, project, topic, TestIds.next(), childExecutor);

        AgentChatService.Outcome outcome =
                fixture.service()
                        .runTask(
                                AgentChatService.TaskRun.forTask(
                                        fixture.agentId(), project, topic, actor, false),
                                "Run full audit");

        assertThat(outcome.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(outcome.text()).isEqualTo("Audit complete");
        assertThat(outcome.rounds()).isEqualTo(8);
        assertThat(requests).hasSize(9);
        // Usage on Outcome and persisted root run includes the summary call (350 prompt, 75 completion, 40 cached).
        long expectedPrompt = 2_000L * 6 + 9_500L + 350L + 1_100L;
        long expectedCompletion = 20L * 7 + 75L + 30L;
        long expectedCached = 10L * 7 + 40L + 100L;
        assertThat(outcome.metrics().promptTokens()).isEqualTo(expectedPrompt);
        assertThat(outcome.metrics().completionTokens()).isEqualTo(expectedCompletion);
        assertThat(outcome.metrics().cachedTokens()).isEqualTo(expectedCached);
        assertThat(fixture.root().getPromptTokens()).isEqualTo(expectedPrompt);

        // Post-compaction main request preserves verbatim briefing system & initial user task, plus compacted summary.
        ModelClient.Request firstReq = requests.get(0);
        ModelClient.Request summaryReq = requests.get(7);
        ModelClient.Request postCompactionReq = requests.get(8);
        assertThat(summaryReq.tools()).isEmpty();
        assertThat(text(postCompactionReq.messages().get(0)))
                .isEqualTo(text(firstReq.messages().get(0)));
        assertThat(text(postCompactionReq.messages().get(1)))
                .isEqualTo(text(firstReq.messages().get(1)));
        assertThat(text(postCompactionReq.messages().get(2))).contains("In-memory summary only");

        // Summary is strictly in-memory for the current run: NEVER written to project/topic/agent memory.
        verify(fixture.projectMemories(), never()).update(any(), any(), any());
        verify(fixture.projectMemories(), never()).edit(any(), any(), any(), any());
        verify(fixture.agentMemories(), never()).save(any(), any(), any());
        verify(fixture.agentMemories(), never()).edit(any(), any(), any(), any());
    }

    @Test
    void contextLengthOverflowRecoversOnceOrDeliversClearFailureReason() {
        Long actor = TestIds.next(), project = TestIds.next(), topic = TestIds.next();
        ModelClient failingModel = model();
        when(failingModel.stream(any(), any()))
                .thenReturn(
                        Mono.error(
                                ModelFailureException.contextLengthExceeded(
                                        new IllegalStateException("maximum context length"))));
        var failingFixture =
                fixture(failingModel, actor, project, topic, TestIds.next(), childExecutor);

        failingFixture
                .service()
                .replyToMention(failingFixture.event(), failingFixture.agentId(), "超长初始任务");

        verify(failingFixture.messages())
                .sendAsAgent(
                        eq(failingFixture.agentId()),
                        eq(topic),
                        argThat(
                                req -> {
                                    String msg = String.valueOf(req.getContent().get("text"));
                                    return msg.contains("上下文") && msg.contains("上限");
                                }));
        assertThat(failingFixture.root().getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(failingFixture.root().getFailureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        verify(failingModel, times(1)).stream(any(), any());
    }

    private boolean childPrompt(ModelClient.Request request) {
        return text(request.messages().getFirst()).contains("temporary subagent");
    }

    private Mono<ModelClient.Reply> reply(String content) {
        return Mono.just(
                new ModelClient.Reply(
                        new ModelMessage.AssistantMessage(content, List.of(), null), null));
    }

    private Mono<ModelClient.Reply> toolCall(String name, String arguments) {
        return toolCalls(new ModelMessage.ToolCall("call-1", name, arguments));
    }

    private Mono<ModelClient.Reply> toolCalls(ModelMessage.ToolCall... calls) {
        return Mono.just(
                new ModelClient.Reply(
                        new ModelMessage.AssistantMessage("", List.of(calls), null), null));
    }

    private McpSchema.Tool mcpTool(String name) {
        return McpSchema.Tool.builder(name, Map.of("type", "object"))
                .annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).build())
                .build();
    }

    private static String text(ModelMessage message) {
        return switch (message) {
            case ModelMessage.SystemMessage system -> system.text();
            case ModelMessage.UserMessage user -> user.text();
            case ModelMessage.AssistantMessage assistant -> assistant.text();
            case ModelMessage.ToolResponseMessage ignored -> "";
        };
    }

    private WorkspaceEntity workspace(Long projectId) {
        WorkspaceEntity workspace = new WorkspaceEntity();
        workspace.setId(TestIds.next());
        workspace.setProjectId(projectId);
        workspace.setIsDefault(true);
        return workspace;
    }

    private record CodeLocation(Long workspaceId, String path) {}

    private record WorkspaceRun(
            Fixture fixture, WorkspaceEntity workspace, AtomicInteger childCalls) {}

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS))
                throw new AssertionError("latch was not released");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                if (!latch.await(5, TimeUnit.SECONDS))
                    throw new AssertionError("latch was not released");
                break;
            } catch (InterruptedException exception) {
                interrupted = true;
            } finally {
                if (interrupted) Thread.interrupted();
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private record Fixture(
            AgentChatService service,
            MessageSentEvent event,
            Long agentId,
            MessageService messages,
            AgentRunService runs,
            AgentRunEntity root,
            WorkspaceService workspaces,
            SandboxFiles codeAccess,
            SandboxSessionManager sessions,
            AttachmentService attachments,
            Long replyMessageId,
            TopicService groups,
            ChatHistoryService history,
            ProjectMemoryService projectMemories,
            TopicMemoryService groupMemory,
            AgentMemoryService agentMemories,
            AgentService agents,
            AgentApplicationService agentApplications,
            ProjectAccessService access,
            SkillService skills) {}
}
