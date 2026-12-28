package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentApplicationService;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.service.AttachmentService;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.dto.MessageSendRequest;
import qg.qgent.chat.dto.TopicMemberResponse;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.event.DirectMessageSentEvent;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.service.ChatHistoryService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.tool.GitHubCapability;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.entity.AgentPlanEntity;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentPlanMapper;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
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
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.service.SkillService;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkspaceRepositoryService;
import qg.qgent.workspace.service.WorkspaceService;

/**
 * 端到端行为测试：覆盖 #61 完整消息交付、Topic 与私聊概述、Agent 计划维护与隔离、
 * 以及工作状态与右侧面板实时/刷新口径。
 */
class AgentPlanAndDeliveryFlowTest {
    private final ExecutorService childExecutor = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        childExecutor.shutdownNow();
    }

    @Test
    void topicAndDirectSmallTasksDeliverOnceWithoutStreamingLeakWorkspaceOrPlanAdoption() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        when(fx.model.streamAttempt(any(), any(), any()))
            .thenAnswer(inv -> {
                java.util.function.Consumer<String> onDelta = inv.getArgument(1);
                onDelta.accept("第一片");
                onDelta.accept("第二片");
                return reply("直接回答完成");
            });

        // Topic 小任务
        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), 1L, "USER", fx.memberId, List.of()),
            fx.agentA,
            "什么是幂等？");
        // 私聊小任务
        fx.chatService.replyToDirectMessage(
            new DirectMessageSentEvent(fx.memberId, fx.projectId, fx.directId, TestIds.next(), fx.agentA, null),
            "今天星期几？");

        assertThat(fx.sentTopicMessages).hasSize(1);
        assertThat(fx.sentTopicMessages.getFirst().content()).containsEntry("text", "直接回答完成");
        assertThat(fx.sentDirectMessages).hasSize(1);
        assertThat(fx.sentDirectMessages.getFirst().content()).containsEntry("text", "直接回答完成");

        // 全程不产生 agent-run.delta 或 clearText，不虚构工作区或计划。
        assertThat(fx.frames).noneMatch(f -> "agent-run.delta".equals(f.type()));
        assertThat(fx.frames)
            .filteredOn(f -> "agent-run.updated".equals(f.type()))
            .allSatisfy(f -> {
                assertThat(f.payload()).doesNotContainKey("clearText");
                assertThat(f.payload().get("workspace")).isNull();
                assertThat(f.payload().get("planAdopted")).isEqualTo(false);
            });
    }

    @Test
    void topicLargeTaskSendsOverviewUpdatesPlanUsesWorkspaceAndClearsRunDetailsAfterFinish() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
            .thenAnswer(inv -> {
                java.util.function.Consumer<String> onDelta = inv.getArgument(1);
                return switch (round.incrementAndGet()) {
                    case 1 -> {
                        onDelta.accept("过渡思考文字，不应进聊天流");
                        yield toolCall(
                            "send_topic_message",
                            "{\"text\":\"我将先核对代码再给出修改方案。\"}");
                    }
                    case 2 -> toolCall(
                        "update_plan",
                        """
                        {"steps":[
                          {"content":"核对现有实现","status":"in_progress"},
                          {"content":"输出结论","status":"pending"}
                        ]}
                        """);
                    case 3 -> toolCall("read_file", "{\"path\":\"src/Demo.java\"}");
                    case 4 -> toolCall(
                        "update_plan",
                        """
                        {"steps":[
                          {"content":"核对现有实现","status":"completed"},
                          {"content":"输出结论","status":"in_progress"}
                        ]}
                        """);
                    default -> reply("核对完成，这是最终结论。");
                };
            });

        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), 1L, "USER", fx.memberId, List.of()),
            fx.agentA,
            "帮我排查并修改 Demo.java");

        // 概述与最终回复是两条独立完整消息，概述不带 mentions。
        assertThat(fx.sentTopicMessages).hasSize(2);
        assertThat(fx.sentTopicMessages.get(0).content())
            .containsEntry("text", "我将先核对代码再给出修改方案。");
        assertThat(fx.sentTopicMessages.get(0).mentions()).isEmpty();
        assertThat(fx.sentTopicMessages.get(1).content())
            .containsEntry("text", "核对完成，这是最终结论。");

        List<RealtimeFrame> runFrames = fx.frames.stream()
            .filter(f -> "agent-run.updated".equals(f.type()))
            .toList();
        assertThat(fx.frames).noneMatch(f -> "agent-run.delta".equals(f.type()));
        // 运行期间出现计划采用、工作区与执行步骤。
        assertThat(runFrames)
            .anySatisfy(f -> {
                assertThat(f.payload()).containsEntry("planAdopted", true);
                assertThat(f.payload()).containsEntry("currentPlanStep", "核对现有实现");
                assertThat(f.payload()).containsEntry("planCompletedCount", 0);
                assertThat(f.payload()).containsEntry("planTotalCount", 2);
            });
        assertThat(runFrames)
            .anySatisfy(f -> assertThat(f.payload().get("workspace")).isNotNull());
        // 终态帧移除工作区与步骤。
        RealtimeFrame terminal = runFrames.getLast();
        assertThat(terminal.payload())
            .containsEntry("status", "SUCCEEDED")
            .containsEntry("workspace", null)
            .containsEntry("activity", null);
        assertThat((List<?>) terminal.payload().get("steps")).isEmpty();

        // 运行结束后快照不含工作区和步骤，但计划仍然保留真实状态（不会自动完成或删除）。
        AgentRunSnapshot ended =
            fx.streams.recentRuns(fx.projectId, fx.topicId, fx.memberId, 20).getFirst();
        assertThat(ended.workspace()).isNull();
        assertThat(ended.steps()).isEmpty();

        AgentPlanResponse persisted =
            fx.planService.getPlan(fx.memberId, fx.projectId, fx.topicId, fx.agentA);
        assertThat(persisted.steps())
            .containsExactly(
                new PlanStep("核对现有实现", PlanStepStatus.COMPLETED),
                new PlanStep("输出结论", PlanStepStatus.IN_PROGRESS));
    }

    @Test
    void directLargeTaskSendsOverviewAndFinalReplyIndependentlyWithIsolatedPlan() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
            .thenAnswer(inv -> switch (round.incrementAndGet()) {
                case 1 -> toolCall("send_direct_message", "{\"text\":\"好的，我先梳理步骤并开始处理。\"}");
                case 2 -> toolCall(
                    "update_plan",
                    "{\"steps\":[{\"content\":\"私聊任务一\",\"status\":\"in_progress\"}]}");
                default -> reply("私聊任务已处理完毕。");
            });

        fx.chatService.replyToDirectMessage(
            new DirectMessageSentEvent(fx.memberId, fx.projectId, fx.directId, TestIds.next(), fx.agentA, null),
            "帮我重构这段逻辑");

        assertThat(fx.sentDirectMessages).hasSize(2);
        assertThat(fx.sentDirectMessages.get(0).content())
            .containsEntry("text", "好的，我先梳理步骤并开始处理。");
        assertThat(fx.sentDirectMessages.get(1).content())
            .containsEntry("text", "私聊任务已处理完毕。");

        // 私聊计划与同 Agent 在 Topic 的计划隔离。
        assertThat(fx.planService.getPlan(fx.memberId, fx.projectId, fx.directId, fx.agentA).steps())
            .containsExactly(new PlanStep("私聊任务一", PlanStepStatus.IN_PROGRESS));
        assertThat(fx.planService.getPlan(fx.memberId, fx.projectId, fx.topicId, fx.agentA).steps())
            .isEmpty();
    }

    @Test
    void topicAgentsMaintainIndependentPlansCanReadColleagueAndCannotReadOutsideOrOverwrite() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        Long outsideAgent = TestIds.next();
        doThrow(new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_NOT_IN_TOPIC", "只能查询当前 Topic 内 Agent 的计划"))
            .when(fx.topics).requireTopicAgent(fx.topicId, outsideAgent);

        // Agent B 先写入自己的计划。
        fx.planService.replacePlan(
            fx.projectId,
            fx.topicId,
            fx.agentB,
            List.of(new PlanStep("前端联调登录页", PlanStepStatus.IN_PROGRESS)));

        List<ModelClient.Request> observedRequests = new CopyOnWriteArrayList<>();
        AtomicInteger round = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
            .thenAnswer(inv -> {
                observedRequests.add(inv.getArgument(0));
                return switch (round.incrementAndGet()) {
                    case 1 -> toolCall("read_agent_plan", "{\"agentId\":\"" + fx.agentB + "\"}");
                    case 2 -> toolCall("read_agent_plan", "{\"agentId\":\"" + outsideAgent + "\"}");
                    case 3 -> toolCall(
                        "update_plan",
                        "{\"steps\":[{\"content\":\"后端接口开发\",\"status\":\"in_progress\"}]}");
                    default -> reply("已对齐前端计划。");
                };
            });

        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), 1L, "USER", fx.memberId, List.of()),
            fx.agentA,
            "看看前端进度并更新你自己的计划");

        // Agent A 读到了 Agent B 的计划，但读取跨 Topic/非成员 Agent 失败。
        ModelMessage.ToolResponseMessage readPeerResponse =
            (ModelMessage.ToolResponseMessage) observedRequests.get(1).messages().getLast();
        assertThat(readPeerResponse.responses().getFirst().responseData())
            .contains("前端联调登录页");
        ModelMessage.ToolResponseMessage readOutsideResponse =
            (ModelMessage.ToolResponseMessage) observedRequests.get(2).messages().getLast();
        assertThat(readOutsideResponse.responses().getFirst().responseData())
            .contains("AGENT_NOT_IN_TOPIC");

        // 两个 Agent 的计划彼此独立，Agent A 无法代写 Agent B。
        assertThat(fx.planService.getPlan(fx.memberId, fx.projectId, fx.topicId, fx.agentA).steps())
            .containsExactly(new PlanStep("后端接口开发", PlanStepStatus.IN_PROGRESS));
        assertThat(fx.planService.getPlan(fx.memberId, fx.projectId, fx.topicId, fx.agentB).steps())
            .containsExactly(new PlanStep("前端联调登录页", PlanStepStatus.IN_PROGRESS));
    }

    @Test
    void smallFollowupSeesPersistedPlanInContextWithoutMisreportingOldStepAndLaterRunCanClearIt() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        // 上次运行留下的未完成计划。
        fx.planService.replacePlan(
            fx.projectId,
            fx.topicId,
            fx.agentA,
            List.of(new PlanStep("旧任务执行中步骤", PlanStepStatus.IN_PROGRESS)));

        List<ModelClient.Request> followupRequests = new CopyOnWriteArrayList<>();
        when(fx.model.streamAttempt(any(), any(), any()))
            .thenAnswer(inv -> {
                followupRequests.add(inv.getArgument(0));
                return reply("这是一个简单问题的直接回答");
            });

        fx.frames.clear();
        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), 2L, "USER", fx.memberId, List.of()),
            fx.agentA,
            "这个接口路径是什么？");

        // 上下文带入了旧计划，便于 Agent 判断。
        assertThat(((ModelMessage.UserMessage) followupRequests.getFirst().messages().get(1)).text())
            .contains("旧任务执行中步骤");
        // 但本次小任务未调用 update_plan，运行事件绝不能把旧步骤误报为当前活动。
        assertThat(fx.frames)
            .filteredOn(f -> "agent-run.updated".equals(f.type()))
            .allSatisfy(f -> {
                assertThat(f.payload()).containsEntry("planAdopted", false);
                assertThat(f.payload().get("currentPlanStep")).isNull();
            });
        // 旧计划依然完整保留。
        assertThat(fx.planService.getPlan(fx.memberId, fx.projectId, fx.topicId, fx.agentA).steps())
            .containsExactly(new PlanStep("旧任务执行中步骤", PlanStepStatus.IN_PROGRESS));

        // 下一次运行调用 update_plan([]) 清空后无法回看旧版。
        AtomicInteger clearRound = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any()))
            .thenAnswer(inv -> clearRound.incrementAndGet() == 1
                ? toolCall("update_plan", "{\"steps\":[]}")
                : reply("已清空旧计划"));
        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), 3L, "USER", fx.memberId, List.of()),
            fx.agentA,
            "清空旧计划");

        assertThat(fx.planService.getPlan(fx.memberId, fx.projectId, fx.topicId, fx.agentA).steps())
            .isEmpty();
    }

    @Test
    void toolArgumentFailuresRemainDistinctFromExecutionFailures() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        AtomicInteger round = new AtomicInteger();
        List<String> responses = new CopyOnWriteArrayList<>();
        when(fx.model.streamAttempt(any(), any(), any())).thenAnswer(inv -> {
            ModelClient.Request request = inv.getArgument(0);
            if (request.messages().getLast() instanceof ModelMessage.ToolResponseMessage tools) {
                responses.add(tools.responses().getFirst().responseData());
            }
            return switch (round.incrementAndGet()) {
                case 1 -> toolCall("read_file", "{}");
                case 2 -> toolCall("run_command", "{\"command\":\"\"}");
                case 3 -> toolCall("read_file", "{\"path\":\"broken.txt\"}");
                default -> reply("已记录工具错误");
            };
        });

        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), List.of()),
            fx.agentA,
            "检查错误分类");

        assertThat(responses).hasSize(3);
        assertThat(responses.get(0)).contains("INVALID_ARGUMENT");
        assertThat(responses.get(1)).contains("INVALID_ARGUMENT");
        assertThat(responses.get(2)).contains("TOOL_FAILED", "file service unavailable");
    }

    @Test
    void childUsingItsPresetWorkspacePublishesTheActualWorkspaceToTheRootPanel() {
        HarnessFixture fx = new HarnessFixture(childExecutor);
        AtomicInteger rootRound = new AtomicInteger();
        AtomicInteger childRound = new AtomicInteger();
        when(fx.model.streamAttempt(any(), any(), any())).thenAnswer(inv -> {
            ModelClient.Request request = inv.getArgument(0);
            boolean child = ((ModelMessage.SystemMessage) request.messages().getFirst()).text().contains("temporary subagent");
            if (child) {
                return childRound.incrementAndGet() == 1
                    ? toolCall("read_file", "{\"path\":\"src/Demo.java\"}")
                    : reply("子任务完成");
            }
            if (rootRound.incrementAndGet() == 1) {
                return toolCall("start_subagent", "{\"instruction\":\"读取文件\",\"workspaceId\":\"" + fx.defaultWorkspaceId + "\"}");
            }
            return reply("完成");
        });

        fx.chatService.replyToMention(
            new MessageSentEvent(fx.memberId, fx.projectId, fx.topicId, TestIds.next(), List.of()),
            fx.agentA,
            "让子 Agent 在指定工作区读取文件");

        assertThat(fx.frames).anySatisfy(frame -> {
            assertThat(frame.type()).isEqualTo("agent-run.updated");
            assertThat(frame.payload().get("workspace"))
                .isEqualTo(
                        Map.of(
                                "workspaceId",
                                fx.defaultWorkspaceId.toString(),
                                "name",
                                "工作区 #" + fx.defaultWorkspaceId));
        });
    }

    private static ModelClient.Reply reply(String text) {
        return new ModelClient.Reply(
            new ModelMessage.AssistantMessage(text, List.of(), null),
            "stop",
            ModelClient.Usage.ZERO);
    }

    private static ModelClient.Reply toolCall(String toolName, String argsJson) {
        return new ModelClient.Reply(
            new ModelMessage.AssistantMessage(
                "",
                List.of(new ModelMessage.ToolCall("call-" + TestIds.next(), toolName, argsJson)),
                null),
            "tool_calls",
            ModelClient.Usage.ZERO);
    }

    private static final class HarnessFixture {
        final Long projectId = TestIds.next();
        final Long topicId = TestIds.next();
        final Long directId = TestIds.next();
        final Long memberId = TestIds.next();
        final Long agentA = TestIds.next();
        final Long agentB = TestIds.next();
        final Long defaultWorkspaceId = TestIds.next();

        final ModelClient model = mock(ModelClient.class, CALLS_REAL_METHODS);
        final TopicService topics = mock(TopicService.class);
        final MessageService messages = mock(MessageService.class);
        final RealtimeHub realtime = mock(RealtimeHub.class);
        final AgentPlanService planService;
        final AgentStreamService streams;
        final AgentChatService chatService;

        final List<MessageSendRequest> sentTopicMessages = new CopyOnWriteArrayList<>();
        final List<MessageSendRequest> sentDirectMessages = new CopyOnWriteArrayList<>();
        final List<RealtimeFrame> frames = new CopyOnWriteArrayList<>();

        HarnessFixture(ExecutorService childExecutor) {
            ObjectMapper json = new ObjectMapper();
            when(model.modelName()).thenReturn("test-model");

            // Topic & Direct stubs
            TopicEntity topic = new TopicEntity();
            topic.setId(topicId);
            topic.setProjectId(projectId);
            topic.setName("功能联调");
            topic.setKind(TopicEntity.KIND_TOPIC);
            TopicEntity direct = new TopicEntity();
            direct.setId(directId);
            direct.setProjectId(projectId);
            direct.setName("私聊");
            direct.setKind(TopicEntity.KIND_DIRECT);
            when(topics.requireTopic(projectId, topicId, memberId)).thenReturn(topic);
            when(topics.requireTopicMember(projectId, topicId, memberId)).thenReturn(topic);
            when(topics.requireTopicMember(projectId, directId, memberId)).thenReturn(direct);
            when(topics.memberUserIds(topicId)).thenReturn(Set.of(memberId));
            when(topics.memberUserIds(directId)).thenReturn(Set.of(memberId));
            when(topics.members(memberId, projectId, topicId))
                .thenReturn(List.of(
                    new TopicMemberResponse(memberId.toString(), "成员", null, null, "USER", null),
                    new TopicMemberResponse(agentA.toString(), "后端 Agent", null, null, "AGENT", "后端"),
                    new TopicMemberResponse(agentB.toString(), "前端 Agent", null, null, "AGENT", "前端")));

            DirectConversationMapper directMapper = mock(DirectConversationMapper.class);
            when(directMapper.countAgentPeer(directId, agentA)).thenReturn(1);

            // Agent stubs
            AgentEntity entityA = new AgentEntity();
            entityA.setId(agentA);
            entityA.setProjectId(projectId);
            entityA.setName("后端 Agent");
            entityA.setStatus(AgentEntity.STATUS_ACTIVE);
            AgentEntity entityB = new AgentEntity();
            entityB.setId(agentB);
            entityB.setProjectId(projectId);
            entityB.setName("前端 Agent");
            entityB.setStatus(AgentEntity.STATUS_ACTIVE);
            Map<Long, AgentEntity> agentStore = Map.of(agentA, entityA, agentB, entityB);
            AgentMapper agentMapper = mock(AgentMapper.class);
            when(agentMapper.selectById(any())).thenAnswer(inv -> agentStore.get(inv.getArgument(0)));
            when(agentMapper.selectBatchIds(any())).thenAnswer(inv -> {
                Iterable<Long> ids = inv.getArgument(0);
                List<AgentEntity> out = new ArrayList<>();
                for (Long id : ids) {
                    if (agentStore.containsKey(id)) out.add(agentStore.get(id));
                }
                return out;
            });
            AgentService agentService = mock(AgentService.class);
            when(agentService.requireActiveProjectAgent(projectId, agentA)).thenReturn(entityA);
            when(agentService.requireActiveProjectAgent(projectId, agentB)).thenReturn(entityB);

            // Realtime capture
            doAnswer(inv -> {
                frames.add(inv.getArgument(1));
                return null;
            }).when(realtime).broadcastToUsers(any(), any());

            // In-memory AgentPlanMapper
            Map<String, AgentPlanEntity> planStore = new ConcurrentHashMap<>();
            AgentPlanMapper planMapper = mock(AgentPlanMapper.class);
            doAnswer(inv -> {
                Long p = inv.getArgument(0), t = inv.getArgument(1), a = inv.getArgument(2);
                String stepsJson = inv.getArgument(3);
                LocalDateTime now = inv.getArgument(4);
                planStore.compute(t + ":" + a, (k, existing) -> {
                    AgentPlanEntity e = existing == null ? new AgentPlanEntity() : existing;
                    if (existing == null) {
                        e.setId(TestIds.next());
                        e.setProjectId(p);
                        e.setTopicId(t);
                        e.setAgentId(a);
                        e.setRevision(1L);
                    } else {
                        e.setRevision(e.getRevision() + 1);
                    }
                    e.setStepsJson(stepsJson);
                    e.setUpdatedAt(now);
                    return e;
                });
                return null;
            }).when(planMapper).upsert(any(), any(), any(), any(), any());
            when(planMapper.selectByTopicAndAgent(any(), any()))
                .thenAnswer(inv -> planStore.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
            when(planMapper.selectByProjectAndTopic(any(), any()))
                .thenAnswer(inv -> {
                    Long p = inv.getArgument(0), t = inv.getArgument(1);
                    return planStore.values().stream()
                        .filter(e -> p.equals(e.getProjectId()) && t.equals(e.getTopicId()))
                        .sorted(Comparator.comparing(AgentPlanEntity::getUpdatedAt).reversed())
                        .toList();
                });

            this.planService =
                new AgentPlanService(planMapper, agentMapper, topics, directMapper, realtime, json);

            // In-memory Runs & Tools
            Map<Long, AgentRunEntity> runStore = new ConcurrentHashMap<>();
            AgentRunMapper runMapper = mock(AgentRunMapper.class);
            when(runMapper.selectRecentRoots(any(), any(), any(Boolean.class), anyInt()))
                .thenAnswer(inv -> {
                    Long p = inv.getArgument(0), t = inv.getArgument(1);
                    boolean activeOnly = inv.getArgument(2);
                    return runStore.values().stream()
                        .filter(r -> p.equals(r.getProjectId()) && t.equals(r.getTopicId()) && r.getParentRunId() == null)
                        .filter(r -> !activeOnly || r.getStatus() == RunStatus.RUNNING || r.getStatus() == RunStatus.CANCELLING)
                        .sorted(Comparator.comparing(AgentRunEntity::getCreatedAt).reversed())
                        .toList();
                });
            AgentRunToolMapper toolMapper = mock(AgentRunToolMapper.class);

            WorkspaceEntity defaultWs = new WorkspaceEntity();
            defaultWs.setId(defaultWorkspaceId);
            defaultWs.setProjectId(projectId);
            defaultWs.setTopicId(topicId);
            WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
            when(workspaceMapper.selectById(defaultWorkspaceId)).thenReturn(defaultWs);
            when(workspaceMapper.selectBatchIds(any())).thenReturn(List.of(defaultWs));
            WorkspaceService workspaceService = mock(WorkspaceService.class);
            when(workspaceService.findByTopic(projectId, topicId))
                .thenReturn(java.util.Optional.of(defaultWs));
            when(workspaceService.ensureForTopic(projectId, topicId)).thenReturn(defaultWs);
            when(workspaceService.require(projectId, defaultWorkspaceId)).thenReturn(defaultWs);

            ProjectAccessService access = mock(ProjectAccessService.class);
            this.streams =
                new AgentStreamService(
                    runMapper, toolMapper, topics, realtime, agentMapper, workspaceMapper, access, planService);

            AgentRunService runService = mock(AgentRunService.class);
            when(runService.startRoot(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    AgentRunEntity run = new AgentRunEntity();
                    run.setId(TestIds.next());
                    run.setAgentId(inv.getArgument(0));
                    run.setProjectId(inv.getArgument(1));
                    run.setTopicId(inv.getArgument(2));
                    run.setTriggerMessageId(inv.getArgument(3));
                    run.setCreatedBy(inv.getArgument(4));
                    run.setInstruction(inv.getArgument(5));
                    run.setStatus(RunStatus.RUNNING);
                    run.setRounds(0);
                    run.setPromptTokens(0L);
                    run.setCachedTokens(0L);
                    run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
                    runStore.put(run.getId(), run);
                    return run;
                });
            when(runService.startChild(any(), any(), any())).thenAnswer(inv -> {
                AgentRunEntity parent = inv.getArgument(0);
                AgentRunEntity child = new AgentRunEntity();
                child.setId(TestIds.next());
                child.setProjectId(parent.getProjectId());
                child.setTopicId(parent.getTopicId());
                child.setAgentId(parent.getAgentId());
                child.setParentRunId(parent.getId());
                child.setWorkspaceId(inv.getArgument(2));
                child.setCreatedBy(parent.getCreatedBy());
                child.setStatus(RunStatus.RUNNING);
                child.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
                runStore.put(child.getId(), child);
                return child;
            });
            doAnswer(inv -> {
                AgentRunEntity child = inv.getArgument(0);
                child.setStatus(inv.getArgument(1));
                return null;
            }).when(runService).finish(any(), any(), any(), anyInt());
            doAnswer(inv -> {
                AgentRunEntity run = inv.getArgument(0);
                run.setStatus(inv.getArgument(1));
                run.setResult(inv.getArgument(2));
                run.setRounds(inv.getArgument(3));
                run.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
                runStore.put(run.getId(), run);
                return null;
            }).when(runService).finishRoot(any(), any(), any(), anyInt());

            // Message capture
            AtomicLong msgSeq = new AtomicLong();
            when(messages.sendAsAgent(anyLong(), eq(topicId), any()))
                .thenAnswer(inv -> captureMsg(sentTopicMessages, inv.getArgument(2), msgSeq));
            when(messages.sendAsAgent(anyLong(), eq(topicId), any(), any()))
                .thenAnswer(inv -> captureMsg(sentTopicMessages, inv.getArgument(3), msgSeq));
            when(messages.replyInConversation(anyLong(), eq(directId), any()))
                .thenAnswer(inv -> captureMsg(sentDirectMessages, inv.getArgument(2), msgSeq));

            // Briefing & coding tools
            ChatHistoryService history = mock(ChatHistoryService.class);
            when(history.recentMessages(any(), any(), any(), anyInt())).thenReturn(List.of());
            SkillService skills = mock(SkillService.class);
            when(skills.publishedCatalog(any(), any())).thenReturn(List.of());
            ProjectMemoryService projectMemory = mock(ProjectMemoryService.class);
            when(projectMemory.get(any(), any()))
                .thenReturn(new ProjectMemoryResponse(projectId.toString(), "", LocalDateTime.now()));
            TopicMemoryService topicMemory = mock(TopicMemoryService.class);
            when(topicMemory.read(any(), any()))
                .thenReturn(new TopicMemoryResponse(projectId.toString(), topicId.toString(), "", null));
            AgentMemoryService agentMemory = mock(AgentMemoryService.class);
            when(agentMemory.view(any(), any())).thenReturn("");

            when(model.contextWindow()).thenReturn(AiModelProperties.DEFAULT_CONTEXT_WINDOW);
            WorkspaceRepositoryService repoService = mock(WorkspaceRepositoryService.class);
            BriefingService briefing =
                new BriefingService(
                    topics,
                    history,
                    skills,
                    projectMemory,
                    topicMemory,
                    agentMemory,
                    planService,
                    workspaceService,
                    repoService,
                    java.time.Clock.systemUTC());

            SandboxFiles files = mock(SandboxFiles.class);
            when(files.readFile(eq(defaultWorkspaceId), eq("broken.txt"), anyInt(), anyInt(), anyInt()))
                .thenThrow(new IllegalStateException("file service unavailable"));
            when(files.readFile(eq(defaultWorkspaceId), eq("src/Demo.java"), anyInt(), anyInt(), anyInt()))
                .thenReturn(ToolOutput.ok("class Demo {}\n"));

            this.chatService =
                qg.qgent.harness.runtime.AgentChatFixtures.create(
                    new GitHubCapability(mock(SandboxCommands.class), mock(GitHubRepositoryService.class)),
                    mock(SandboxCommands.class),
                    workspaceService,
                    mock(WorkspaceRepositoryService.class),
                    new AgentLoop(model, HarnessMetrics.noop(), 10, 4, Duration.ofSeconds(15)),
                    json,
                    briefing,
                    skills,
                    history,
                    messages,
                    runService,
                    streams,
                    mock(SandboxSessionManager.class),
                    files,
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
                    planService);
        }

        private static MessageResponse captureMsg(
            List<MessageSendRequest> sink, MessageSendRequest req, AtomicLong seq) {
            sink.add(req);
            MessageResponse res = new MessageResponse(String.valueOf(TestIds.next()), null, seq.incrementAndGet(), null, null, null, null, null, null, null, null, null);
            return res;
        }
    }
}
