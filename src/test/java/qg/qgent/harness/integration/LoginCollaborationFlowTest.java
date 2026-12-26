package qg.qgent.harness.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import qg.qgent.support.MapperTestSupport;
import org.springframework.context.ApplicationEventPublisher;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.entity.MessageEntity;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.event.UserMentionListener;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.MessageMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.MessageViews;
import qg.qgent.chat.service.TopicService;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.metrics.HarnessMetrics;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.model.AiModelProperties;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelStream;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.runtime.AgentChatService;
import qg.qgent.harness.runtime.AgentLoop;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSession;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * 端到端行为验证（#57）：从消息公共入口驱动「完成登录功能」Topic 中两位用户与两位项目 Agent 的完整协作，
 * 覆盖普通讨论、并行提及与去重、工具运行中追加消息、最终回复提及人与 Agent、超过 20 次交接无额度限制，
 * 以及非发起人独立停止目标 Agent 运行。
 */
class LoginCollaborationFlowTest {
    private final ExecutorService dispatchExecutor = Executors.newFixedThreadPool(8);
    private final ExecutorService childExecutor = Executors.newFixedThreadPool(4);

    @BeforeAll
    static void initMappers() {
        MapperTestSupport.configuration(TopicMapper.class, MessageMapper.class);
    }

    @AfterEach
    void tearDown() {
        dispatchExecutor.shutdownNow();
        childExecutor.shutdownNow();
    }

    @Test
    void loginFeatureCollaborationFlowFromPublicMessageEntry() throws Exception {
        CountDownLatch feToolEntered = new CountDownLatch(1);
        CountDownLatch releaseFeTool = new CountDownLatch(1);
        CountDownLatch beStarted = new CountDownLatch(1);
        CountDownLatch beFollowUpDone = new CountDownLatch(1);
        CountDownLatch allDone = new CountDownLatch(1);

        AtomicInteger beCalls = new AtomicInteger();
        AtomicInteger feCalls = new AtomicInteger();
        AtomicReference<List<String>> feSecondRoundUserTexts = new AtomicReference<>();

        var harness = new CollaborationHarness();
        when(harness.model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request req = invocation.getArgument(0);
                    String sys = text(req.messages().getFirst());
                    if (sys.contains("你是后端 Agent")) {
                        int call = beCalls.incrementAndGet();
                        if (call == 1) {
                            beStarted.countDown();
                            return toolCall(
                                    "send_topic_message",
                                    "{\"text\":\"POST /api/login 已就绪，返回 token\",\"mentions\":[{\"type\":\"AGENT\",\"id\":\""
                                            + harness.feAgentId
                                            + "\"}]}");
                        }
                        if (call == 2) {
                            return reply("后端首轮接口开发完成");
                        }
                        beFollowUpDone.countDown();
                        allDone.countDown();
                        return reply("已修复登录 401 鉴权，请验收");
                    }
                    if (sys.contains("你是前端 Agent")) {
                        int call = feCalls.incrementAndGet();
                        if (call == 1) {
                            return toolCall(
                                    "search_chat_history",
                                    "{\"query\":\"登录需求\"}");
                        }
                        feSecondRoundUserTexts.set(
                                req.messages().stream()
                                        .filter(ModelMessage.UserMessage.class::isInstance)
                                        .map(LoginCollaborationFlowTest::text)
                                        .toList());
                        return reply(
                                "联调发现 401，请 <@AGENT:"
                                        + harness.beAgentId
                                        + "> 排查，同时请 <@USER:"
                                        + harness.pmUserId
                                        + "> 确认提示文案");
                    }
                    return reply("ok");
                });

        when(harness.history.searchChatHistory(
                        anyLong(),
                        eq(harness.projectId),
                        eq(harness.loginTopicId),
                        eq("登录需求"),
                        isNull(),
                        isNull(),
                        anyInt()))
                .thenAnswer(invocation -> {
                    feToolEntered.countDown();
                    assertTrue(releaseFeTool.await(5, TimeUnit.SECONDS));
                    return new ChatHistoryService.SearchResult(List.of(), false);
                });

        // 1. 普通讨论不触发任何 Agent
        harness.sendUserMessage(harness.pmUserId, harness.loginTopicId, "大家先对齐一下登录需求", List.of());
        assertThat(harness.runStore.allRuns()).isEmpty();

        // 2. 一条消息并行提及后端与前端（后端重复提及一次，需去重）
        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "请并行开发登录功能",
                List.of(
                        mention("AGENT", harness.beAgentId),
                        mention("AGENT", harness.beAgentId),
                        mention("AGENT", harness.feAgentId)));

        assertTrue(feToolEntered.await(5, TimeUnit.SECONDS), () -> "runs=" + harness.runStore.allRuns() + " msgs=" + harness.sentMessages());
        assertTrue(beStarted.await(5, TimeUnit.SECONDS));

        // 3. 前端工具运行中，另一位人类成员（前端同事）追加要求；后端也会通过工具发消息 @ 前端
        harness.sendUserMessage(
                harness.feUserId,
                harness.loginTopicId,
                "补充：密码输入框需要支持明文切换",
                List.of(mention("AGENT", harness.feAgentId)));

        // 等待后端首轮主动消息发出并被入队后再放行前端工具，验证工具不被打断且有序消费
        waitUntil(() -> harness.sentMessages().stream().anyMatch(m -> m.contains("POST /api/login 已就绪")));
        releaseFeTool.countDown();

        assertTrue(beFollowUpDone.await(10, TimeUnit.SECONDS));
        assertTrue(allDone.await(10, TimeUnit.SECONDS));
        waitUntil(() -> harness.sentMessages().stream().anyMatch(m -> m.contains("已修复登录 401 鉴权")));

        // 验证前端第二轮收到了两位不同发送者的追加消息且按序出现
        assertThat(feSecondRoundUserTexts.get())
                .anySatisfy(msg -> assertThat(msg).contains("补充：密码输入框需要支持明文切换"))
                .anySatisfy(msg -> assertThat(msg).contains("POST /api/login 已就绪"));

        // 验证最终回复提及了人类产品经理并产生真实通知
        verify(harness.notifications, timeout(5000).atLeastOnce())
                .notify(
                        eq(harness.pmUserId),
                        eq(harness.projectId),
                        eq(harness.loginTopicId),
                        eq("MESSAGE_MENTION"),
                        anyString(),
                        contains("确认提示文案"),
                        any());

        // 验证前端与后端均为独立根运行，后端重启后产生了新的独立根运行
        List<AgentRunEntity> roots =
                harness.runStore.allRuns().stream()
                        .filter(r -> r.getParentRunId() == null)
                        .toList();
        assertThat(roots.stream().filter(r -> r.getAgentId().equals(harness.feAgentId)).count())
                .isEqualTo(1);
        assertThat(roots.stream().filter(r -> r.getAgentId().equals(harness.beAgentId)).count())
                .isEqualTo(2);
    }

    @Test
    void moreThanTwentyAgentHandoffsSucceedWithoutQuotaLimit() throws Exception {
        final int targetHandoffs = 22;
        AtomicInteger handoffs = new AtomicInteger();
        CountDownLatch completed = new CountDownLatch(1);
        var harness = new CollaborationHarness();

        when(harness.model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request req = invocation.getArgument(0);
                    String sys = text(req.messages().getFirst());
                    int step = handoffs.incrementAndGet();
                    if (step > targetHandoffs) {
                        completed.countDown();
                        return reply("22 次交接全部完成");
                    }
                    Long nextAgent =
                            sys.contains("你是前端 Agent") ? harness.beAgentId : harness.feAgentId;
                    return reply("交接 #" + step + " 请 <@AGENT:" + nextAgent + "> 继续");
                });

        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "开始持续联调",
                List.of(mention("AGENT", harness.feAgentId)));

        assertTrue(completed.await(15, TimeUnit.SECONDS), () -> "runs=" + harness.runStore.allRuns() + " msgs=" + harness.sentMessages());
        waitUntil(() -> harness.sentMessages().stream().anyMatch(m -> m.contains("22 次交接全部完成")));

        assertThat(handoffs.get()).isEqualTo(targetHandoffs + 1);
        assertThat(harness.runStore.allRuns())
                .hasSize(targetHandoffs + 1)
                .allSatisfy(run -> assertThat(run.getParentRunId()).isNull());
    }

    @Test
    void nonInitiatorStopsOnlyTargetAgentInCurrentTopicAndNaturalLanguageStopUsesMentionFlow()
            throws Exception {
        CountDownLatch targetLoginBeStarted = new CountDownLatch(1);
        CountDownLatch childStarted = new CountDownLatch(1);
        CountDownLatch loginFeStarted = new CountDownLatch(1);
        CountDownLatch otherTopicBeStarted = new CountDownLatch(1);
        CountDownLatch releaseHealthyRuns = new CountDownLatch(1);
        AtomicBoolean targetBeWasInterrupted = new AtomicBoolean();
        AtomicInteger loginBeCalls = new AtomicInteger();
        AtomicReference<String> nlStopSeenByFe = new AtomicReference<>();
        CountDownLatch nlStopHandled = new CountDownLatch(1);

        var harness = new CollaborationHarness();
        when(harness.model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request req = invocation.getArgument(0);
                    String sys = text(req.messages().getFirst());
                    String userText = text(req.messages().get(1));
                    if (sys.contains("temporary subagent")) {
                        childStarted.countDown();
                        ModelStream stream = invocation.getArgument(2);
                        return stream.await(new CompletableFuture<ModelClient.Reply>());
                    }
                    if (sys.contains("你是后端 Agent") && userText.contains("目标运行-登录")) {
                        if (loginBeCalls.incrementAndGet() == 1) {
                            targetLoginBeStarted.countDown();
                            return toolCall("start_subagent", "{\"instruction\":\"后台检查\"}");
                        }
                        ModelStream stream = invocation.getArgument(2);
                        try {
                            return stream.await(new CompletableFuture<ModelClient.Reply>());
                        } catch (CancellationException cancelled) {
                            targetBeWasInterrupted.set(true);
                            throw cancelled;
                        }
                    }
                    if (sys.contains("你是后端 Agent") && userText.contains("其他话题任务")) {
                        otherTopicBeStarted.countDown();
                        assertTrue(releaseHealthyRuns.await(5, TimeUnit.SECONDS));
                        return reply("其他 Topic 后端完成");
                    }
                    if (sys.contains("你是前端 Agent")) {
                        if (userText.contains("先停下来")) {
                            nlStopSeenByFe.set(userText);
                            nlStopHandled.countDown();
                            return reply("好的，我先暂停当前改动");
                        }
                        loginFeStarted.countDown();
                        assertTrue(releaseHealthyRuns.await(5, TimeUnit.SECONDS));
                        return reply("前端不受影响完成");
                    }
                    return reply("ok");
                });

        // 发起人 pmUser 在登录 Topic 同时触发后端和前端，并在另一个 Topic 触发同一个后端 Agent
        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "目标运行-登录",
                List.of(mention("AGENT", harness.beAgentId)));
        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "前端独立任务",
                List.of(mention("AGENT", harness.feAgentId)));
        harness.sendUserMessage(
                harness.pmUserId,
                harness.otherTopicId,
                "其他话题任务",
                List.of(mention("AGENT", harness.beAgentId)));

        assertTrue(targetLoginBeStarted.await(5, TimeUnit.SECONDS), () -> "runs=" + harness.runStore.allRuns() + " msgs=" + harness.sentMessages());
        assertTrue(childStarted.await(5, TimeUnit.SECONDS));
        assertTrue(loginFeStarted.await(5, TimeUnit.SECONDS));
        assertTrue(
                otherTopicBeStarted.await(5, TimeUnit.SECONDS),
                () -> "runs=" + harness.runStore.allRuns() + " msgs=" + harness.sentMessages());

        // 非发起人（普通成员 feUser）直接停止登录 Topic 中的后端 Agent
        int cancelled =
                harness.runStore.cancelTopicAgent(
                        harness.feUserId, harness.projectId, harness.loginTopicId, harness.beAgentId);
        assertThat(cancelled).isEqualTo(1);

        // 等待目标根运行与子运行均进入 CANCELLED，而无需等待模型回复
        waitUntil(
                () ->
                        harness.runStore.allRuns().stream()
                                .filter(
                                        r ->
                                                r.getTopicId().equals(harness.loginTopicId)
                                                        && r.getAgentId().equals(harness.beAgentId))
                                .allMatch(r -> r.getStatus() == RunStatus.CANCELLED));

        // 放行同 Topic 前端 Agent 与另一 Topic 后端 Agent，确认二者完全不受影响
        releaseHealthyRuns.countDown();
        waitUntil(
                () ->
                        harness.sentMessages().stream().anyMatch(m -> m.contains("前端不受影响完成"))
                                && harness.sentMessages().stream()
                                        .anyMatch(m -> m.contains("其他 Topic 后端完成")));

        // 再次验证自然语言要求停止仍走普通提及流程，由模型处理
        harness.sendUserMessage(
                harness.feUserId,
                harness.loginTopicId,
                "先停下来",
                List.of(mention("AGENT", harness.feAgentId)));
        assertTrue(nlStopHandled.await(5, TimeUnit.SECONDS));
        assertThat(nlStopSeenByFe.get()).contains("先停下来");
    }

    @Test
    void orderedAdmissionPreventsLaterSequenceFromOvertakingDelayedEarlierDispatchWhileKeepingOtherKeysParallel()
            throws Exception {
        CountDownLatch firstTaskSubmitted = new CountDownLatch(1);
        CountDownLatch releaseFirstTask = new CountDownLatch(1);
        CountDownLatch beParallelDone = new CountDownLatch(1);
        CountDownLatch feAllDone = new CountDownLatch(1);
        AtomicInteger submittedCount = new AtomicInteger();
        CopyOnWriteArrayList<String> feObservedOrder = new CopyOnWriteArrayList<>();

        Executor delayedFirstExecutor =
                command -> {
                    int idx = submittedCount.incrementAndGet();
                    dispatchExecutor.execute(
                            () -> {
                                if (idx == 1) {
                                    firstTaskSubmitted.countDown();
                                    try {
                                        assertTrue(releaseFirstTask.await(5, TimeUnit.SECONDS));
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }
                                command.run();
                            });
                };

        var harness = new CollaborationHarness(delayedFirstExecutor);
        when(harness.model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request req = invocation.getArgument(0);
                    String sys = text(req.messages().getFirst());
                    if (sys.contains("你是后端 Agent")) {
                        beParallelDone.countDown();
                        return reply("后端并行完成");
                    }
                    if (sys.contains("你是前端 Agent")) {
                        req.messages().stream()
                                .filter(ModelMessage.UserMessage.class::isInstance)
                                .map(LoginCollaborationFlowTest::text)
                                .forEach(feObservedOrder::add);
                        feAllDone.countDown();
                        return reply("按序处理完成");
                    }
                    return reply("ok");
                });

        // 1. 发送 seq=1 给前端 Agent，其异步任务被执行器延迟启动
        MessageResponse firstMsg =
                harness.sendUserMessage(
                        harness.pmUserId,
                        harness.loginTopicId,
                        "第一步：初始化登录页",
                        List.of(mention("AGENT", harness.feAgentId)));
        assertTrue(firstTaskSubmitted.await(5, TimeUnit.SECONDS));

        // 2. 在 seq=1 尚未开始执行前，立刻发送 seq=2 给同一前端 Agent，并同时触发另一键后端 Agent
        harness.sendUserMessage(
                harness.feUserId,
                harness.loginTopicId,
                "第二步：补充验证码",
                List.of(mention("AGENT", harness.feAgentId)));
        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "后端独立并行任务",
                List.of(mention("AGENT", harness.beAgentId)));

        // 另一键后端 Agent 不受阻塞，立即并行完成；前端同键只提交了 1 个 worker（seq=2 在源头直接入队）
        assertTrue(beParallelDone.await(5, TimeUnit.SECONDS));
        assertThat(submittedCount.get()).isEqualTo(2);

        // 3. 放行被延迟的 seq=1 任务，验证 seq=1 先作为根运行启动，seq=2 排在其后被消费
        releaseFirstTask.countDown();
        assertTrue(feAllDone.await(5, TimeUnit.SECONDS));
        assertThat(feObservedOrder).hasSize(2);
        assertThat(feObservedOrder.get(0)).contains("第一步：初始化登录页").doesNotContain("第二步：补充验证码");
        assertThat(feObservedOrder.get(1)).contains("第二步：补充验证码");
        assertThat(
                        harness.runStore.allRuns().stream()
                                .filter(r -> r.getAgentId().equals(harness.feAgentId))
                                .findFirst()
                                .orElseThrow()
                                .getTriggerMessageId())
                .isEqualTo(Long.valueOf(firstMsg.getId()));
    }

    @Test
    void directStopDiscardsPendingInRunFollowUpsAndAllowsFreshMentionToStartNewRun()
            throws Exception {
        CountDownLatch firstRunBlocked = new CountDownLatch(1);
        CountDownLatch freshRunDone = new CountDownLatch(1);
        AtomicInteger beCalls = new AtomicInteger();
        AtomicReference<String> freshRunInput = new AtomicReference<>();

        var harness = new CollaborationHarness();
        when(harness.model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    ModelClient.Request req = invocation.getArgument(0);
                    String userText = text(req.messages().get(1));
                    if (beCalls.incrementAndGet() == 1) {
                        firstRunBlocked.countDown();
                        ModelStream stream = invocation.getArgument(2);
                        return stream.await(new CompletableFuture<ModelClient.Reply>());
                    }
                    freshRunInput.set(userText);
                    freshRunDone.countDown();
                    return reply("新任务已完成");
                });

        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "旧任务：开发登录",
                List.of(mention("AGENT", harness.beAgentId)));
        assertTrue(firstRunBlocked.await(5, TimeUnit.SECONDS));

        // 在旧运行期间追加一条未消费的提及
        harness.sendUserMessage(
                harness.feUserId,
                harness.loginTopicId,
                "旧运行期间的追问：顺便加审计",
                List.of(mention("AGENT", harness.beAgentId)));

        // 直接停止该 Agent：旧运行取消，且未消费的追问不得触发自动重启
        assertThat(
                        harness.runStore.cancelTopicAgent(
                                harness.feUserId,
                                harness.projectId,
                                harness.loginTopicId,
                                harness.beAgentId))
                .isEqualTo(1);
        waitUntil(
                () ->
                        harness.runStore.allRuns().stream()
                                .allMatch(r -> r.getStatus() == RunStatus.CANCELLED));
        Thread.sleep(200);
        assertThat(harness.runStore.allRuns()).hasSize(1);
        assertThat(beCalls.get()).isEqualTo(1);

        // 停止之后发来全新的提及：必须能启动新的独立根运行
        harness.sendUserMessage(
                harness.pmUserId,
                harness.loginTopicId,
                "重新开工：只做手机号登录",
                List.of(mention("AGENT", harness.beAgentId)));
        assertTrue(freshRunDone.await(5, TimeUnit.SECONDS));
        waitUntil(
                () ->
                        harness.runStore.allRuns().stream()
                                .filter(r -> r.getStatus() == RunStatus.SUCCEEDED)
                                .count()
                                == 1);
        assertThat(harness.runStore.allRuns()).hasSize(2);
        assertThat(freshRunInput.get())
                .contains("重新开工：只做手机号登录")
                .doesNotContain("旧运行期间的追问");
    }

    @Test
    void failureWithQueuedFollowUpRemainsObservableAndSubsequentWorkStillDispatches()
            throws Exception {
        CountDownLatch failingReplyEntered = new CountDownLatch(1);
        CountDownLatch releaseFailingReply = new CountDownLatch(1);
        AtomicInteger beCalls = new AtomicInteger();

        var harness = new CollaborationHarness();
        when(harness.model.streamAttempt(any(), any(), any()))
                .thenAnswer(invocation -> {
                    int call = beCalls.incrementAndGet();
                    if (call == 1) {
                        return reply("第一轮完成但落库将失败");
                    }
                    return reply("后续有效任务成功");
                });

        // 先落库三条普通用户消息作为真实触发消息（不自动触发监听）
        MessageResponse m1 =
                harness.sendUserMessage(harness.pmUserId, harness.loginTopicId, "首次任务", List.of());
        MessageResponse m2 =
                harness.sendUserMessage(harness.feUserId, harness.loginTopicId, "后续有效任务", List.of());
        MessageResponse m3 =
                harness.sendUserMessage(harness.pmUserId, harness.loginTopicId, "第三轮正常任务", List.of());

        // 在首次 Agent 回复写库前暂停，方便在 FINISHING 状态下入队 secondEvent，再抛出异常
        harness.onBeforeAgentInsert.set(
                () -> {
                    failingReplyEntered.countDown();
                    try {
                        assertTrue(releaseFailingReply.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("simulated agent reply write failure");
                });

        MessageSentEvent firstEvent =
                new MessageSentEvent(
                        harness.pmUserId,
                        harness.projectId,
                        harness.loginTopicId,
                        Long.valueOf(m1.getId()),
                        m1.getSequence(),
                        "USER",
                        harness.pmUserId,
                        List.of(mention("AGENT", harness.beAgentId)));
        MessageSentEvent secondEvent =
                new MessageSentEvent(
                        harness.feUserId,
                        harness.projectId,
                        harness.loginTopicId,
                        Long.valueOf(m2.getId()),
                        m2.getSequence(),
                        "USER",
                        harness.feUserId,
                        List.of(mention("AGENT", harness.beAgentId)));

        Future<?> firstFuture =
                dispatchExecutor.submit(
                        () ->
                                harness.agentChatService.replyToMention(
                                        firstEvent, harness.beAgentId, "首次任务"));
        assertTrue(failingReplyEntered.await(5, TimeUnit.SECONDS));

        // 此时第一轮 runTask 已进入 FINISHING，入队后续有效提及到 nextRunQueue
        harness.agentChatService.replyToMention(secondEvent, harness.beAgentId, "后续有效任务");
        releaseFailingReply.countDown();

        // 首次失败不得被静默吞掉：调用方必须收到异常
        Throwable thrown =
                org.assertj.core.api.Assertions.catchThrowable(
                        () -> firstFuture.get(5, TimeUnit.SECONDS));
        assertThat(thrown)
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(thrown.getCause()).hasMessageContaining("simulated agent reply write failure");

        // 后续排队的有效任务已正常完成，且槽位已释放，新提及可继续正常调度
        assertThat(harness.sentMessages()).anyMatch(m -> m.contains("后续有效任务成功"));
        MessageSentEvent thirdEvent =
                new MessageSentEvent(
                        harness.pmUserId,
                        harness.projectId,
                        harness.loginTopicId,
                        Long.valueOf(m3.getId()),
                        m3.getSequence(),
                        "USER",
                        harness.pmUserId,
                        List.of(mention("AGENT", harness.beAgentId)));
        harness.agentChatService.replyToMention(thirdEvent, harness.beAgentId, "第三轮正常任务");
        assertThat(beCalls.get()).isEqualTo(3);
    }

    private final class CollaborationHarness {
        final Long projectId = TestIds.next();
        final Long loginTopicId = TestIds.next();
        final Long otherTopicId = TestIds.next();
        final Long pmUserId = TestIds.next();
        final Long feUserId = TestIds.next();
        final Long feAgentId = TestIds.next();
        final Long beAgentId = TestIds.next();

        final ObjectMapper json = new ObjectMapper();
        final ModelClient model = mock(ModelClient.class, CALLS_REAL_METHODS);
        final ChatHistoryService history = mock(ChatHistoryService.class);
        final NotificationService notifications = mock(NotificationService.class);
        final RealtimeHub realtime = mock(RealtimeHub.class);
        final TopicService topics = mock(TopicService.class);
        final InMemoryRunService runStore;
        final MessageService messageService;
        final AgentChatService agentChatService;

        private final Map<Long, MessageEntity> storedMessages = new ConcurrentHashMap<>();
        private final Map<Long, AtomicLong> sequences = new ConcurrentHashMap<>();
        private final CopyOnWriteArrayList<String> sentTexts = new CopyOnWriteArrayList<>();
        final AtomicReference<Runnable> onBeforeAgentInsert = new AtomicReference<>();

        CollaborationHarness() {
            this(dispatchExecutor);
        }

        CollaborationHarness(Executor listenerExecutor) {
            TopicEntity loginTopic = topic(loginTopicId, "完成登录功能");
            TopicEntity otherTopic = topic(otherTopicId, "支付模块");
            TopicMapper topicMapper = mock(TopicMapper.class);
            when(topicMapper.selectById(loginTopicId)).thenReturn(loginTopic);
            when(topicMapper.selectById(otherTopicId)).thenReturn(otherTopic);
            when(topicMapper.selectOne(any()))
                    .thenAnswer(invocation -> {
                        var wrapper =
                                (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>)
                                        invocation.getArgument(0);
                        wrapper.getSqlSegment();
                        return wrapper.getParamNameValuePairs().values().contains(otherTopicId)
                                ? otherTopic
                                : loginTopic;
                    });

            MessageMapper messageMapper = mock(MessageMapper.class);
            when(messageMapper.insert(any(MessageEntity.class)))
                    .thenAnswer(invocation -> {
                        MessageEntity entity = invocation.getArgument(0);
                        if ("AGENT".equals(entity.getSenderType())) {
                            Runnable hook = onBeforeAgentInsert.getAndSet(null);
                            if (hook != null) hook.run();
                        }
                        if (entity.getId() == null) entity.setId(TestIds.next());
                        storedMessages.put(entity.getId(), entity);
                        sentTexts.add(entity.getContent());
                        return 1;
                    });
            when(messageMapper.selectById(anyLong()))
                    .thenAnswer(invocation -> storedMessages.get(invocation.getArgument(0)));
            when(messageMapper.nextSequence(anyLong()))
                    .thenAnswer(
                            invocation ->
                                    sequences
                                            .computeIfAbsent(
                                                    invocation.getArgument(0), k -> new AtomicLong())
                                            .incrementAndGet());

            UserMapper userMapper = mock(UserMapper.class);
            when(userMapper.selectById(pmUserId)).thenReturn(user(pmUserId, "产品经理"));
            when(userMapper.selectById(feUserId)).thenReturn(user(feUserId, "前端同事"));

            AgentEntity feAgent = agent(feAgentId, "前端 Agent", "负责登录页面与前端联调", "你是前端 Agent");
            AgentEntity beAgent = agent(beAgentId, "后端 Agent", "负责登录接口与鉴权", "你是后端 Agent");
            AgentMapper agentMapper = mock(AgentMapper.class);
            when(agentMapper.selectById(feAgentId)).thenReturn(feAgent);
            when(agentMapper.selectById(beAgentId)).thenReturn(beAgent);

            AgentService agentService = mock(AgentService.class);
            when(agentService.requireActiveProjectAgent(projectId, feAgentId)).thenReturn(feAgent);
            when(agentService.requireActiveProjectAgent(projectId, beAgentId)).thenReturn(beAgent);

            List<TopicMemberResponse> loginMembers =
                    List.of(
                            new TopicMemberResponse(
                                    pmUserId.toString(), "产品经理", null, "pm@example.com", "USER"),
                            new TopicMemberResponse(
                                    feUserId.toString(), "前端同事", null, "fe@example.com", "USER"),
                            new TopicMemberResponse(
                                    feAgentId.toString(), "前端 Agent", null, null, "AGENT", "负责登录页面"),
                            new TopicMemberResponse(
                                    beAgentId.toString(), "后端 Agent", null, null, "AGENT", "负责登录接口"));
            when(topics.members(anyLong(), eq(projectId), eq(loginTopicId))).thenReturn(loginMembers);
            when(topics.members(anyLong(), eq(projectId), eq(otherTopicId))).thenReturn(loginMembers);
            when(topics.groupAgentIds(loginTopicId)).thenReturn(List.of(feAgentId, beAgentId));
            when(topics.groupAgentIds(otherTopicId)).thenReturn(List.of(beAgentId));
            when(topics.memberUserIds(anyLong())).thenReturn(Set.of(pmUserId, feUserId));
            when(topics.requireTopic(eq(projectId), eq(loginTopicId), anyLong())).thenReturn(loginTopic);
            when(topics.requireTopic(eq(projectId), eq(otherTopicId), anyLong())).thenReturn(otherTopic);
            when(topics.requireTopicMember(eq(projectId), eq(loginTopicId), anyLong()))
                    .thenReturn(loginTopic);
            when(topics.requireTopicMember(eq(projectId), eq(otherTopicId), anyLong()))
                    .thenReturn(otherTopic);

            AtomicReference<MessageSentListener> agentListenerRef = new AtomicReference<>();
            AtomicReference<UserMentionListener> userListenerRef = new AtomicReference<>();
            ApplicationEventPublisher publisher =
                    event -> {
                        if (event instanceof MessageSentEvent sent) {
                            MessageSentListener agentListener = agentListenerRef.get();
                            if (agentListener != null) agentListener.onMessageSent(sent);
                            UserMentionListener userListener = userListenerRef.get();
                            if (userListener != null)
                                dispatchExecutor.execute(() -> userListener.onMessageSent(sent));
                        }
                    };

            MessageViews views =
                    new MessageViews(
                            userMapper,
                            agentMapper,
                            mock(AttachmentService.class),
                            json);
            this.messageService =
                    new MessageService(
                            messageMapper,
                            topicMapper,
                            mock(DirectConversationMapper.class),
                            userMapper,
                            topics,
                            json,
                            mock(EventService.class),
                            notifications,
                            views,
                            publisher);

            AgentStreamService streams =
                    new AgentStreamService(
                            mock(AgentRunMapper.class),
                            mock(AgentRunToolMapper.class),
                            topics,
                            realtime,
                            agentMapper,
                            mock(qg.qgent.workspace.mapper.WorkspaceMapper.class),
                            mock(ProjectAccessService.class),
                            qg.qgent.support.TestPlans.empty());
            this.runStore = new InMemoryRunService(messageService, topics, streams);

            ProjectMemoryService projectMemories = mock(ProjectMemoryService.class);
            when(projectMemories.get(any(), eq(projectId)))
                    .thenReturn(new ProjectMemoryResponse(projectId.toString(), "", LocalDateTime.now()));
            TopicMemoryService topicMemories = mock(TopicMemoryService.class);
            when(topicMemories.read(eq(projectId), anyLong()))
                    .thenReturn(new TopicMemoryResponse(projectId.toString(), loginTopicId.toString(), "", null));
            AgentMemoryService agentMemories = mock(AgentMemoryService.class);
            when(agentMemories.view(eq(projectId), anyLong())).thenReturn("");
            SkillService skills = mock(SkillService.class);
            when(skills.publishedCatalog(anyLong(), eq(projectId))).thenReturn(List.of());
            when(history.recentMessages(anyLong(), eq(projectId), anyLong(), anyInt()))
                    .thenReturn(List.of());

            WorkspaceService workspaces = mock(WorkspaceService.class);
            WorkspaceRepositoryService workspaceRepos = mock(WorkspaceRepositoryService.class);
            when(model.contextWindow()).thenReturn(AiModelProperties.DEFAULT_CONTEXT_WINDOW);

            BriefingService briefing =
                    new BriefingService(
                            topics,
                            history,
                            skills,
                            projectMemories,
                            topicMemories,
                            agentMemories,
                            qg.qgent.support.TestPlans.empty(),
                            workspaces,
                            workspaceRepos,
                            java.time.Clock.systemUTC());

            SandboxSessionManager sessions = mock(SandboxSessionManager.class);

            GitHubCapability github =
                    new GitHubCapability(
                            mock(SandboxCommands.class), mock(GitHubRepositoryService.class));
            AgentLoop loop = new AgentLoop(model, HarnessMetrics.noop(), 12, 4, Duration.ofSeconds(15));
            this.agentChatService =
                    new AgentChatService(
                            github,
                            mock(SandboxCommands.class),
                            workspaces,
                            mock(WorkspaceRepositoryService.class),
                            loop,
                            json,
                            briefing,
                            skills,
                            history,
                            messageService,
                            runStore,
                            streams,
                            sessions,
                            mock(SandboxFiles.class),
                            mock(AttachmentService.class),
                            projectMemories,
                            topicMemories,
                            agentMemories,
                            agentService,
                            mock(AgentApplicationService.class),
                            mock(ProjectAccessService.class),
                            mock(McpToolCallbacks.class),
                            childExecutor,
                            4,
                            qg.qgent.harness.metrics.HarnessMetrics.noop(),
                            qg.qgent.support.TestPlans.empty());

            agentListenerRef.set(
                    new MessageSentListener(
                            messageMapper, agentChatService, messageService, topics, listenerExecutor));
            userListenerRef.set(new UserMentionListener(messageMapper, topicMapper, messageService));
        }

        MessageResponse sendUserMessage(Long actor, Long topicId, String text, List<Mention> mentions) {
            MessageSendRequest req = new MessageSendRequest();
            req.setType("TEXT");
            req.setContent(Map.of("text", text));
            req.setMentions(mentions);
            return messageService.send(actor, projectId, topicId, req);
        }

        List<String> sentMessages() {
            return List.copyOf(sentTexts);
        }

        private TopicEntity topic(Long id, String name) {
            TopicEntity entity = new TopicEntity();
            entity.setId(id);
            entity.setProjectId(projectId);
            entity.setName(name);
            entity.setDefaultTopic(false);
            return entity;
        }

        private UserEntity user(Long id, String displayName) {
            UserEntity entity = new UserEntity();
            entity.setId(id);
            entity.setDisplayName(displayName);
            return entity;
        }

        private AgentEntity agent(Long id, String name, String desc, String prompt) {
            AgentEntity entity = new AgentEntity();
            entity.setId(id);
            entity.setProjectId(projectId);
            entity.setName(name);
            entity.setDescription(desc);
            entity.setSystemPrompt(prompt);
            entity.setStatus(AgentEntity.STATUS_ACTIVE);
            return entity;
        }
    }

    private static final class InMemoryRunService extends AgentRunService {
        private final Map<Long, AgentRunEntity> store = new ConcurrentHashMap<>();
        private final TopicService topics;
        private final AgentStreamService streams;
        private final Map<Long, Runnable> signals = new ConcurrentHashMap<>();

        InMemoryRunService(MessageService messages, TopicService topics, AgentStreamService streams) {
            super(
                    mock(AgentRunMapper.class),
                    mock(AgentRunToolMapper.class),
                    messages,
                    topics,
                    mock(ProjectAccessService.class),
                    streams);
            this.topics = topics;
            this.streams = streams;
        }

        Collection<AgentRunEntity> allRuns() {
            return List.copyOf(store.values());
        }

        @Override
        public AgentRunEntity startRoot(
                Long agentId, Long projectId, Long conversationId, Long triggerMessageId, Long actor, String instruction) {
            AgentRunEntity run = new AgentRunEntity();
            run.setId(TestIds.next());
            run.setProjectId(projectId);
            run.setTopicId(conversationId);
            run.setAgentId(agentId);
            run.setTriggerMessageId(triggerMessageId);
            run.setCreatedBy(actor);
            run.setInstruction(instruction);
            run.setStatus(RunStatus.RUNNING);
            run.setRounds(0);
            run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            store.put(run.getId(), run);
            return run;
        }

        @Override
        public AgentRunEntity startChild(AgentRunEntity root, String instruction, Long workspaceId) {
            AgentRunEntity run = new AgentRunEntity();
            run.setId(TestIds.next());
            run.setProjectId(root.getProjectId());
            run.setTopicId(root.getTopicId());
            run.setAgentId(root.getAgentId());
            run.setTriggerMessageId(root.getTriggerMessageId());
            run.setParentRunId(root.getId());
            run.setWorkspaceId(workspaceId);
            run.setCreatedBy(root.getCreatedBy());
            run.setInstruction(instruction);
            run.setStatus(RunStatus.RUNNING);
            run.setRounds(0);
            run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            store.put(run.getId(), run);
            return run;
        }

        @Override
        public void save(AgentRunEntity run) {
            store.put(run.getId(), run);
        }

        @Override
        public void finish(AgentRunEntity run, RunStatus status, String result, int rounds) {
            run.setStatus(status);
            run.setResult(result);
            run.setRounds((run.getRounds() == null ? 0 : run.getRounds()) + rounds);
            run.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
            store.put(run.getId(), run);
        }

        @Override
        public synchronized void finishRoot(AgentRunEntity run, RunStatus status, String result, int rounds) {
            AgentRunEntity current = store.get(run.getId());
            if (current != null && current.getStatus() == RunStatus.CANCELLING) {
                run.setStatus(RunStatus.CANCELLED);
                run.setResult("Agent 运行已取消");
            } else {
                run.setStatus(status);
                run.setResult(result);
            }
            run.setRounds((run.getRounds() == null ? 0 : run.getRounds()) + rounds);
            run.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
            store.put(run.getId(), run);
        }

        @Override
        public void registerCancellationSignal(Long rootRunId, Runnable signal) {
            signals.put(rootRunId, signal);
            if (isCancelled(rootRunId)) signal.run();
        }

        @Override
        public void unregisterCancellationSignal(Long rootRunId) {
            signals.remove(rootRunId);
        }

        @Override
        public boolean isCancelled(Long rootRunId) {
            AgentRunEntity run = store.get(rootRunId);
            return run != null && run.getStatus().cancelled();
        }

        @Override
        public boolean requestChildCancellation(Long rootRunId, Long childRunId) {
            AgentRunEntity child = store.get(childRunId);
            if (child == null
                    || !Objects.equals(child.getParentRunId(), rootRunId)
                    || child.getStatus() != RunStatus.RUNNING) {
                return false;
            }
            child.setStatus(RunStatus.CANCELLING);
            streams.statusChanged(childRunId, RunStatus.CANCELLING);
            return true;
        }

        @Override
        public synchronized int cancelTopicAgent(Long actor, Long projectId, Long topicId, Long agentId) {
            topics.requireTopicMember(projectId, topicId, actor);
            List<AgentRunEntity> targets =
                    store.values().stream()
                            .filter(r -> Objects.equals(r.getProjectId(), projectId))
                            .filter(r -> Objects.equals(r.getTopicId(), topicId))
                            .filter(r -> Objects.equals(r.getAgentId(), agentId))
                            .filter(r -> r.getParentRunId() == null)
                            .filter(r -> r.getStatus() == RunStatus.RUNNING)
                            .toList();
            for (AgentRunEntity run : targets) {
                run.setStatus(RunStatus.CANCELLING);
                streams.statusChanged(run.getId(), RunStatus.CANCELLING);
                Runnable signal = signals.get(run.getId());
                if (signal != null) signal.run();
            }
            return targets.size();
        }

        @Override
        public AgentRunEntity findById(Long runId) {
            return store.get(runId);
        }
    }

    private static Mention mention(String type, Long id) {
        Mention m = new Mention();
        m.setType(type);
        m.setId(id);
        return m;
    }

    private static ModelClient.Reply reply(String content) {
        return new ModelClient.Reply(
                    new ModelMessage.AssistantMessage(content, List.of(), null), null);
    }

    private static ModelClient.Reply toolCall(String name, String arguments) {
        return new ModelClient.Reply(
                    new ModelMessage.AssistantMessage(
                            "", List.of(new ModelMessage.ToolCall("call-1", name, arguments)), null),
                    null);
    }

    private static String text(ModelMessage message) {
        if (message instanceof ModelMessage.SystemMessage s) return s.text();
        if (message instanceof ModelMessage.UserMessage u) return u.text();
        if (message instanceof ModelMessage.AssistantMessage a) return a.text();
        return "";
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "timed out waiting for expected collaboration state");
    }
}
