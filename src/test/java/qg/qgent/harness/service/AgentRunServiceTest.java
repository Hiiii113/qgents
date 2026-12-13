package qg.qgent.harness.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.service.TopicService;
import qg.qgent.chat.service.MessageService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.TestIds;

class AgentRunServiceTest {
    private final Long actor = TestIds.next(), projectId = TestIds.next();
    private final Long topicId = TestIds.next(), messageId = TestIds.next();
    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final AgentRunToolMapper toolRuns = mock(AgentRunToolMapper.class);
    private final MessageService messages = mock(MessageService.class);
    private final TopicService topics = mock(TopicService.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final RealtimeHub realtime = mock(RealtimeHub.class);
    private final AgentStreamService streams = new AgentStreamService(
            runs, toolRuns, topics, realtime);
    private final AgentRunService service =
            new AgentRunService(runs, toolRuns, messages, topics, access, streams);

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AgentRunEntity.class);
    }

    @Test
    void marksRunsLeftRunningByAPreviousProcessAsFailed() {
        when(runs.update(isNull(), any())).thenReturn(2);
        when(toolRuns.markInterruptedRunning()).thenReturn(3);

        service.failInterruptedRuns();

        verify(toolRuns).markInterruptedRunning();
        ArgumentCaptor<Wrapper<AgentRunEntity>> wrapper = ArgumentCaptor.forClass(Wrapper.class);
        verify(runs).update(isNull(), wrapper.capture());
        assertThat(
                        ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>)
                                        wrapper.getValue())
                                .getSqlSet())
                .contains("status", "result", "finished_at");
        assertThat(wrapper.getValue().getSqlSegment()).contains("status IN");
        assertThat(
                        ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>)
                                        wrapper.getValue())
                                .getParamNameValuePairs()
                                .values())
                .contains("服务重启，运行已中断", RunStatus.FAILED, RunStatus.RUNNING);
    }

    @Test
    void senderCanCancelOnlyRunningRootsFromTheSelectedMessage() {
        messageFrom(actor);
        when(runs.update(isNull(), any())).thenReturn(2);
        assertThat(service.cancel(actor, projectId, topicId, messageId)).isEqualTo(2);
        ArgumentCaptor<Wrapper<AgentRunEntity>> wrapper = ArgumentCaptor.forClass(Wrapper.class);
        verify(runs).update(isNull(), wrapper.capture());
        String sql = wrapper.getValue().getSqlSegment();
        assertThat(sql)
                .contains(
                        "project_id",
                        "topic_id",
                        "trigger_message_id",
                        "parent_run_id IS NULL",
                        "status");
        verifyNoInteractions(access);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message", "topicAgent", "root", "runById"})
    void acceptedCancellationImmediatelyPublishesStoppingActivity(String target) {
        AgentRunEntity run = runningRoot();
        run.setAgentId(TestIds.next());
        run.setCreatedBy(actor);
        run.setPromptTokens(0L);
        run.setCachedTokens(0L);
        streams.sink(run);
        when(runs.update(isNull(), any())).thenReturn(1);
        when(runs.selectById(run.getId())).thenReturn(run);
        when(runs.selectList(any())).thenReturn(java.util.List.of(run));
        when(runs.selectRecentRoots(projectId, topicId, false, 20)).thenReturn(java.util.List.of(run));
        messageFrom(actor);

        switch (target) {
            case "message" -> assertThat(service.cancel(actor, projectId, topicId, messageId))
                    .isEqualTo(1);
            case "topicAgent" -> assertThat(
                    service.cancelTopicAgent(actor, projectId, topicId, run.getAgentId()))
                    .isEqualTo(1);
            case "root" -> assertThat(service.cancelRoot(run.getId())).isEqualTo(1);
            case "runById" -> assertThat(service.cancelRun(actor, projectId, run.getId()))
                    .isEqualTo(1);
            default -> throw new AssertionError(target);
        }

        ArgumentCaptor<RealtimeFrame> sent = ArgumentCaptor.forClass(RealtimeFrame.class);
        verify(realtime, atLeastOnce()).broadcastToUsers(any(), sent.capture());
        assertThat(sent.getAllValues().getLast().payload())
                .containsEntry("status", "CANCELLING")
                .containsEntry("activity", "正在停止…");
        // 查询在取消写入前读到的 RUNNING 记录不能倒退已发布的取消状态。
        var snapshot = streams.recentRuns(projectId, topicId, actor, 20).getFirst();
        assertThat(snapshot.getStatus()).isEqualTo("CANCELLING");
        assertThat(snapshot.getActivity()).isEqualTo("正在停止…");
    }

    @Test
    void cancelRunSeparatesMemberVisibilityFromStopPermission() {
        AgentRunEntity run = runningRoot();
        Long creator = TestIds.next();
        Long ordinaryMember = TestIds.next();
        Long admin = TestIds.next();
        Long outsider = TestIds.next();
        run.setCreatedBy(creator);
        when(runs.selectById(run.getId())).thenReturn(run);
        when(runs.update(isNull(), any())).thenReturn(1);
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "无权访问"))
                .when(topics).requireTopicMember(projectId, topicId, outsider);
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要管理员权限"))
                .when(access).requireProjectAdmin(projectId, ordinaryMember);

        // 非成员看不到也无法停止。
        assertThatThrownBy(() -> service.cancelRun(outsider, projectId, run.getId()))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("TOPIC_NOT_FOUND");

        // 普通成员能看到运行，但无停止他人运行的权限。
        assertThatThrownBy(() -> service.cancelRun(ordinaryMember, projectId, run.getId()))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("PROJECT_ADMIN_REQUIRED");

        // 发起人和项目管理员均有权停止。
        assertThat(service.cancelRun(creator, projectId, run.getId())).isEqualTo(1);
        assertThat(service.cancelRun(admin, projectId, run.getId())).isEqualTo(1);
        verify(access).requireProjectAdmin(projectId, admin);
    }

    @Test
    void cancellingAnotherUsersExecutionRequiresProjectAdmin() {
        messageFrom(TestIds.next());
        service.cancel(actor, projectId, topicId, messageId);
        verify(access).requireProjectAdmin(projectId, actor);
        verify(runs).update(isNull(), any());
    }

    @Test
    void ordinaryMemberCannotCancelAnotherUsersExecution() {
        messageFrom(TestIds.next());
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目 Admin 权限"))
                .when(access)
                .requireProjectAdmin(projectId, actor);
        assertThatThrownBy(() -> service.cancel(actor, projectId, topicId, messageId))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(runs);
    }

    @Test
    void inaccessibleMessageCannotCancelAnyRun() {
        when(messages.getParticipantMessage(actor, projectId, topicId, messageId))
                .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "消息不存在"));
        assertThatThrownBy(() -> service.cancel(actor, projectId, topicId, messageId))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(access, runs);
    }

    @Test
    void anyTopicMemberCanCancelTargetAgentRunInCurrentTopicWithoutAdmin() {
        Long agentId = TestIds.next();
        AgentRunEntity run = runningRoot();
        run.setAgentId(agentId);
        AtomicInteger signalTriggered = new AtomicInteger();
        service.registerCancellationSignal(run.getId(), signalTriggered::incrementAndGet);
        when(runs.selectList(any())).thenReturn(java.util.List.of(run));
        when(runs.update(isNull(), any())).thenReturn(1);

        int cancelled = service.cancelTopicAgent(actor, projectId, topicId, agentId);

        assertThat(cancelled).isEqualTo(1);
        assertThat(signalTriggered.get()).isEqualTo(1);
        verify(topics).requireTopicMember(projectId, topicId, actor);
        verifyNoInteractions(access);
        ArgumentCaptor<Wrapper<AgentRunEntity>> wrapper = ArgumentCaptor.forClass(Wrapper.class);
        verify(runs).update(isNull(), wrapper.capture());
        assertThat(wrapper.getValue().getSqlSegment())
                .contains("project_id", "topic_id", "agent_id", "parent_run_id IS NULL", "status");
        assertThat(updateValues(wrapper.getValue()))
                .contains(projectId, topicId, agentId, "RUNNING", "CANCELLING");
    }

    @Test
    void nonTopicMemberCannotCancelTopicAgentRun() {
        Long agentId = TestIds.next();
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "TOPIC_FORBIDDEN", "无权访问该 Topic"))
                .when(topics)
                .requireTopicMember(projectId, topicId, actor);

        assertThatThrownBy(() -> service.cancelTopicAgent(actor, projectId, topicId, agentId))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(runs);
    }

    @Test
    void cancellingIdleTopicAgentReturnsZeroWithoutFiringSignals() {
        Long agentId = TestIds.next();
        AgentRunEntity otherRun = runningRoot();
        otherRun.setAgentId(TestIds.next());
        AtomicInteger signalTriggered = new AtomicInteger();
        service.registerCancellationSignal(otherRun.getId(), signalTriggered::incrementAndGet);
        when(runs.selectList(any())).thenReturn(java.util.List.of());
        when(runs.update(isNull(), any())).thenReturn(0);

        assertThat(service.cancelTopicAgent(actor, projectId, topicId, agentId)).isZero();
        assertThat(signalTriggered.get()).isZero();
    }

    @Test
    void resumeClearsThePersistedCompletionTimestamp() throws Exception {
        AgentRunEntity run = new AgentRunEntity();
        run.setFinishedAt(java.time.LocalDateTime.now());
        run.setFailureCode(FailureCode.UPSTREAM_TIMEOUT);
        run.setInstruction("原任务");
        when(runs.updateById(any(AgentRunEntity.class))).thenReturn(1);

        service.resume(run, "继续实现");

        ArgumentCaptor<AgentRunEntity> saved = ArgumentCaptor.forClass(AgentRunEntity.class);
        verify(runs).updateById(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(saved.getValue().getFinishedAt()).isNull();
        assertThat(saved.getValue().getFailureCode()).isNull();
        assertThat(saved.getValue().getInstruction()).contains("继续实现");
        TableField mapping =
                AgentRunEntity.class.getDeclaredField("finishedAt").getAnnotation(TableField.class);
        assertThat(mapping.updateStrategy()).isEqualTo(FieldStrategy.ALWAYS);
    }

    @Test
    void rootFinishKeepsSuccessWhenItsConditionalUpdateWins() {
        AgentRunEntity root = runningRoot();
        when(runs.update(isNull(), any())).thenReturn(1);

        service.finishRoot(root, RunStatus.SUCCEEDED, "完成", 2);

        assertThat(root.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(root.getResult()).isEqualTo("完成");
        assertThat(root.getRounds()).isEqualTo(3);
        assertThat(root.getFinishedAt()).isNotNull();
        ArgumentCaptor<Wrapper<AgentRunEntity>> update = ArgumentCaptor.forClass(Wrapper.class);
        verify(runs).update(isNull(), update.capture());
        assertThat(update.getValue().getSqlSegment()).contains("status");
        assertThat(updateValues(update.getValue())).contains("RUNNING", "SUCCEEDED");
        verify(runs, never()).selectById(root.getId());
    }

    @Test
    void failedRootFinishPersistsFailureCodeWithoutChangingStatusSemantics() {
        AgentRunEntity root = runningRoot();
        root.setFailureCode(FailureCode.UPSTREAM_RATE_LIMITED);
        when(runs.update(isNull(), any())).thenReturn(1);

        service.finishRoot(root, RunStatus.FAILED, "模型服务限流，请稍后重试", 1);

        assertThat(root.getStatus()).isEqualTo(RunStatus.FAILED);
        ArgumentCaptor<Wrapper<AgentRunEntity>> update = ArgumentCaptor.forClass(Wrapper.class);
        verify(runs).update(isNull(), update.capture());
        assertThat(
                        ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>)
                                        update.getValue())
                                .getSqlSet())
                .contains("failure_code");
        assertThat(updateValues(update.getValue()))
                .contains("FAILED", "UPSTREAM_RATE_LIMITED");
    }

    @Test
    void aLateCancellationCannotChangeTheRootAfterItsFinishUpdateWins() {
        AgentRunEntity root = runningRoot();
        messageFrom(actor);
        AtomicReference<String> persistedStatus = new AtomicReference<>("RUNNING");
        AtomicInteger updateCount = new AtomicInteger();
        when(runs.selectList(any()))
                .thenAnswer(invocation ->
                        "RUNNING".equals(persistedStatus.get())
                                ? java.util.List.of(root)
                                : java.util.List.of());
        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            Wrapper<AgentRunEntity> update = invocation.getArgument(1);
                            assertThat(update.getSqlSegment()).contains("status");
                            return switch (updateCount.getAndIncrement()) {
                                case 0 -> {
                                    assertThat(persistedStatus.get()).isEqualTo("RUNNING");
                                    assertThat(updateValues(update))
                                            .contains("RUNNING", "SUCCEEDED");
                                    persistedStatus.set("SUCCEEDED");
                                    assertThat(service.cancel(actor, projectId, topicId, messageId))
                                            .isZero();
                                    yield 1;
                                }
                                case 1 -> {
                                    assertThat(persistedStatus.get()).isEqualTo("SUCCEEDED");
                                    assertThat(updateValues(update))
                                            .contains("RUNNING", "CANCELLING");
                                    yield 0;
                                }
                                default -> throw new AssertionError("Unexpected AgentRun update");
                            };
                        })
                .when(runs)
                .update(isNull(), any());

        service.finishRoot(root, RunStatus.SUCCEEDED, "完成", 2);

        assertThat(persistedStatus.get()).isEqualTo("SUCCEEDED");
        assertThat(root.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(root.getResult()).isEqualTo("完成");
        assertThat(updateCount.get()).isEqualTo(2);
    }

    @Test
    void cancellationThatWinsAtTheRootFinishWriteCannotBeOverwritten() {
        AgentRunEntity root = runningRoot();
        messageFrom(actor);
        when(runs.selectList(any())).thenReturn(java.util.List.of(root));
        AtomicReference<String> persistedStatus = new AtomicReference<>("RUNNING");
        AtomicInteger updateCount = new AtomicInteger();

        org.mockito.Mockito.doAnswer(
                        invocation -> {
                            Wrapper<AgentRunEntity> update = invocation.getArgument(1);
                            assertThat(update.getSqlSegment()).contains("status");
                            return switch (updateCount.getAndIncrement()) {
                                case 0 -> {
                                    assertThat(persistedStatus.get()).isEqualTo("RUNNING");
                                    assertThat(updateValues(update))
                                            .contains("RUNNING", "SUCCEEDED");
                                    assertThat(service.cancel(actor, projectId, topicId, messageId))
                                            .isEqualTo(1);
                                    assertThat(persistedStatus.get()).isEqualTo("CANCELLING");
                                    yield 0;
                                }
                                case 1 -> {
                                    assertThat(persistedStatus.get()).isEqualTo("RUNNING");
                                    assertThat(updateValues(update))
                                            .contains("RUNNING", "CANCELLING");
                                    persistedStatus.set("CANCELLING");
                                    yield 1;
                                }
                                case 2 -> {
                                    assertThat(persistedStatus.get()).isEqualTo("CANCELLING");
                                    assertThat(updateValues(update))
                                            .contains("CANCELLING", "CANCELLED");
                                    persistedStatus.set("CANCELLED");
                                    yield 1;
                                }
                                default -> throw new AssertionError("Unexpected AgentRun update");
                            };
                        })
                .when(runs)
                .update(isNull(), any());

        service.finishRoot(root, RunStatus.SUCCEEDED, "完成", 2);

        assertThat(persistedStatus.get()).isEqualTo("CANCELLED");
        assertThat(root.getStatus()).isEqualTo(RunStatus.CANCELLED);
        assertThat(root.getResult()).isEqualTo("Agent 运行已取消");
        assertThat(root.getRounds()).isEqualTo(3);
        assertThat(root.getFinishedAt()).isNotNull();
        assertThat(updateCount.get()).isEqualTo(3);
        verify(toolRuns).cancelRunningByRunId(root.getId(), root.getFinishedAt());
    }

    @Test
    void cancellingRunSettlesAnyDanglingRunningToolCalls() {
        AgentRunEntity child = runningRoot();
        child.setParentRunId(TestIds.next());
        when(runs.updateById(any(AgentRunEntity.class))).thenReturn(1);

        service.finish(child, RunStatus.CANCELLED, "子 Agent 已停止", 1);

        verify(toolRuns).cancelRunningByRunId(child.getId(), child.getFinishedAt());
    }

    @Test
    void succeedingRunDoesNotCancelToolCalls() {
        AgentRunEntity child = runningRoot();
        child.setParentRunId(TestIds.next());
        when(runs.updateById(any(AgentRunEntity.class))).thenReturn(1);

        service.finish(child, RunStatus.SUCCEEDED, "完成", 1);

        verify(toolRuns, never()).cancelRunningByRunId(any(), any());
    }

    private void messageFrom(Long sender) {
        MessageResponse message = new MessageResponse();
        message.setSenderId(sender.toString());
        when(messages.getParticipantMessage(actor, projectId, topicId, messageId)).thenReturn(message);
    }

    private AgentRunEntity runningRoot() {
        AgentRunEntity root = new AgentRunEntity();
        root.setId(TestIds.next());
        root.setProjectId(projectId);
        root.setTopicId(topicId);
        root.setTriggerMessageId(messageId);
        root.setRounds(1);
        root.setStatus(RunStatus.RUNNING);
        return root;
    }

    private java.util.Collection<Object> updateValues(Wrapper<AgentRunEntity> update) {
        // 枚举状态按名字参与 SQL 绑定，断言仍用字符串直接比对。
        return ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) update)
                .getParamNameValuePairs().values().stream()
                        .map(value -> value instanceof Enum<?> constant ? constant.name() : value)
                        .toList();
    }
}
