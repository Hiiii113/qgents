package qg.qgent.harness.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.chat.dto.MessageResponse;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.support.TestIds;
import qg.qgent.support.TestPlans;
import qg.qgent.workspace.mapper.WorkspaceMapper;

class AgentRunServiceTest {
    private static IsolatedMysql database;
    private final Long actor = TestIds.next(), admin = TestIds.next(), projectId = TestIds.next();
    private final Long topicId = TestIds.next(), messageId = TestIds.next(), agentId = TestIds.next();
    private final MessageService messages = mock(MessageService.class);
    private final TopicService topics = mock(TopicService.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final RealtimeHub realtime = mock(RealtimeHub.class);
    private final List<RealtimeFrame> frames = new ArrayList<>();
    private AgentStreamService streams;
    private AgentRunService service;

    @BeforeAll
    static void openDatabase() throws Exception {
        database = new IsolatedMysql(AgentRunMapper.class, AgentRunToolMapper.class);
    }

    @AfterAll
    static void closeDatabase() throws Exception {
        if (database != null) database.close();
    }

    @BeforeEach
    void setUp() {
        var runs = database.mapper(AgentRunMapper.class);
        var tools = database.mapper(AgentRunToolMapper.class);
        streams = new AgentStreamService(runs, tools, topics, realtime, mock(AgentMapper.class),
            mock(WorkspaceMapper.class), access, TestPlans.empty());
        service = new AgentRunService(runs, tools, messages, topics, access, streams);
        when(topics.memberUserIds(topicId)).thenReturn(Set.of(actor, admin));
        when(access.isProjectAdmin(projectId, admin)).thenReturn(true);
        doAnswer(inv -> {
            if (!admin.equals(inv.getArgument(1))) {
                throw new ApiException(HttpStatus.FORBIDDEN, "PROJECT_ADMIN_REQUIRED", "需要项目管理员权限");
            }
            return null;
        }).when(access).requireProjectAdmin(any(), any());
        doAnswer(inv -> { frames.add(inv.getArgument(1)); return null; })
            .when(realtime).broadcastToUsers(any(), any());
        messageFrom(messageId, actor);
    }

    @Test
    void senderCancelsOnlyRunningRootsFromTheSelectedMessageAndSignalsThem() {
        AgentRunEntity selected = root(messageId);
        AgentRunEntity other = root(TestIds.next());
        AgentRunEntity child = service.startChild(selected, "子任务", null);
        AtomicInteger signals = new AtomicInteger();
        service.registerCancellationSignal(selected.getId(), signals::incrementAndGet);

        assertThat(service.cancel(actor, projectId, topicId, messageId)).isEqualTo(1);
        assertThat(status(selected)).isEqualTo(RunStatus.CANCELLING);
        assertThat(status(other)).isEqualTo(RunStatus.RUNNING);
        assertThat(status(child)).isEqualTo(RunStatus.RUNNING);
        assertThat(signals.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message", "topicAgent", "root", "runById"})
    void acceptedCancellationImmediatelyPublishesStoppingActivity(String target) {
        AgentRunEntity run = root(messageId);
        streams.sink(run);
        int cancelled = switch (target) {
            case "message" -> service.cancel(actor, projectId, topicId, messageId);
            case "topicAgent" -> service.cancelTopicAgent(actor, projectId, topicId, agentId);
            case "root" -> service.cancelRoot(run.getId());
            case "runById" -> service.cancelRun(actor, projectId, run.getId());
            default -> throw new AssertionError(target);
        };
        assertThat(cancelled).isEqualTo(1);
        assertThat(frames.getLast().payload()).containsEntry("status", "CANCELLING")
            .containsEntry("activity", "正在停止…");
        var snapshot = streams.recentRuns(projectId, topicId, actor, 20).getFirst();
        assertThat(snapshot.status()).isEqualTo("CANCELLING");
        assertThat(snapshot.activity()).isEqualTo("正在停止…");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message", "topicAgent", "runById"})
    void agentSenderIdDoesNotGrantCancellationToAUserWithTheSameId(String target) {
        Long initiator = TestIds.next();
        Long outsideAdmin = TestIds.next();
        when(access.isProjectAdmin(projectId, outsideAdmin)).thenReturn(true);
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "无权访问"))
            .when(topics).requireTopicMember(projectId, topicId, outsideAdmin);
        var denied = new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "无权访问");
        when(messages.getParticipantMessage(outsideAdmin, projectId, topicId, messageId)).thenThrow(denied);
        var agentMessage = new MessageResponse(null, null, null, null, null, actor.toString(),
            "AGENT", null, null, null, null, null);
        when(messages.getParticipantMessage(actor, projectId, topicId, messageId)).thenReturn(agentMessage);

        AgentRunEntity run = service.startRoot(agentId, projectId, topicId, messageId, initiator, "任务", null);
        assertThat(streams.recentRuns(projectId, topicId, actor, 20).getFirst().canCancel()).isFalse();
        assertThat(streams.recentRuns(projectId, topicId, initiator, 20).getFirst().canCancel()).isTrue();
        assertThatThrownBy(() -> cancel(target, actor, run)).isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("PROJECT_ADMIN_REQUIRED");
        assertThatThrownBy(() -> cancel(target, outsideAdmin, run)).isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("TOPIC_NOT_FOUND");
        assertThatThrownBy(() -> streams.recentRuns(projectId, topicId, outsideAdmin, 20))
            .isInstanceOf(ApiException.class);
        assertThat(status(run)).isEqualTo(RunStatus.RUNNING);
        assertThat(cancel(target, initiator, run)).isEqualTo(1);

        var another = service.startRoot(agentId, projectId, topicId, messageId, initiator, "另一项任务", null);
        assertThat(streams.recentRuns(projectId, topicId, admin, 20).getFirst().canCancel()).isTrue();
        assertThat(cancel(target, admin, another)).isEqualTo(1);
    }

    @Test
    void topicAgentCancellationChecksEveryTriggerBeforeStoppingAnyRun() {
        AgentRunEntity first = root(messageId);
        Long otherMessage = TestIds.next();
        AgentRunEntity second = service.startRoot(
            agentId, projectId, topicId, otherMessage, TestIds.next(), "任务", null);
        assertThatThrownBy(() -> service.cancelTopicAgent(actor, projectId, topicId, agentId))
            .isInstanceOf(ApiException.class);
        assertThat(status(first)).isEqualTo(RunStatus.RUNNING);
        assertThat(status(second)).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void inaccessibleConversationAndMessageCannotStopRuns() {
        AgentRunEntity run = root(messageId);
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "TOPIC_NOT_FOUND", "无权访问"))
            .when(topics).requireTopicMember(projectId, topicId, actor);
        assertThatThrownBy(() -> service.cancelRun(actor, projectId, run.getId())).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.cancelTopicAgent(actor, projectId, topicId, agentId)).isInstanceOf(ApiException.class);
        when(messages.getParticipantMessage(actor, projectId, topicId, messageId))
            .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "消息不存在"));
        assertThatThrownBy(() -> service.cancel(actor, projectId, topicId, messageId)).isInstanceOf(ApiException.class);
        assertThat(status(run)).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void idleAgentCancellationDoesNotFireOtherRunSignals() {
        AgentRunEntity run = root(messageId);
        AtomicInteger signals = new AtomicInteger();
        service.registerCancellationSignal(run.getId(), signals::incrementAndGet);
        assertThat(service.cancelTopicAgent(actor, projectId, topicId, TestIds.next())).isZero();
        assertThat(signals.get()).isZero();
    }

    @Test
    void resumeClearsPersistedCompletionAndFailureCode() {
        AgentRunEntity run = root(messageId);
        run.setFailureCode(FailureCode.UPSTREAM_TIMEOUT);
        service.finish(run, RunStatus.FAILED, "失败", 1);
        service.resume(run, "继续实现");
        AgentRunEntity resumed = service.findById(run.getId());
        assertThat(resumed.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(resumed.getFinishedAt()).isNull();
        assertThat(resumed.getFailureCode()).isNull();
        assertThat(resumed.getInstruction()).contains("继续实现");
    }

    @Test
    void completedRootRejectsLateCancellationAndPreservesMetricsAndFailureCode() {
        AgentRunEntity run = root(messageId);
        run.setFailureCode(FailureCode.UPSTREAM_RATE_LIMITED);
        addMetrics(run);
        service.finishRoot(run, RunStatus.FAILED, "限流", 2);
        assertThat(service.cancel(actor, projectId, topicId, messageId)).isZero();
        AgentRunEntity finished = service.findById(run.getId());
        assertThat(finished.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(finished.getFailureCode()).isEqualTo(FailureCode.UPSTREAM_RATE_LIMITED);
        assertThat(finished.getResult()).isEqualTo("限流");
        assertCompletion(finished);
        run.setPromptTokens(999L);
        run.setModelName("late-model");
        run.setFailureCode(FailureCode.AGENT_FAILURE);
        service.finishRoot(run, RunStatus.SUCCEEDED, "迟到的成功", 9);
        assertThat(service.findById(run.getId())).usingRecursiveComparison().isEqualTo(finished);
    }

    @Test
    void acceptedCancellationWinsOverRootSuccessAndSettlesDanglingTools() {
        AgentRunEntity run = root(messageId);
        var sink = streams.sink(run);
        sink.toolStarted("pending", "read_file", "{}");
        addMetrics(run);
        run.setFailureCode(FailureCode.UPSTREAM_TIMEOUT);
        service.cancelRoot(run.getId());
        service.finishRoot(run, RunStatus.SUCCEEDED, "完成", 2);
        assertThat(status(run)).isEqualTo(RunStatus.CANCELLED);
        var finished = service.findById(run.getId());
        assertThat(finished.getResult()).isEqualTo("Agent 运行已取消");
        assertThat(finished.getFailureCode()).isNull();
        assertCompletion(finished);
        run.setPromptTokens(999L);
        service.finishRoot(run, RunStatus.FAILED, "迟到的失败", 9);
        assertThat(service.findById(run.getId())).usingRecursiveComparison().isEqualTo(finished);
        sink.finished();
    }

    private void addMetrics(AgentRunEntity run) {
        run.addMetrics(new qg.qgent.harness.runtime.AgentLoop.Metrics(
            100L, 20L, 30L, 4L, 50L, 60L, 70L, 8, 1), "test-model");
    }

    private void assertCompletion(AgentRunEntity run) {
        assertThat(run.getPromptTokens()).isEqualTo(100L);
        assertThat(run.getCompletionTokens()).isEqualTo(20L);
        assertThat(run.getCachedTokens()).isEqualTo(30L);
        assertThat(run.getReasoningTokens()).isEqualTo(4L);
        assertThat(run.getTtftMs()).isEqualTo(50L);
        assertThat(run.getModelTimeMs()).isEqualTo(60L);
        assertThat(run.getToolTimeMs()).isEqualTo(70L);
        assertThat(run.getToolCalls()).isEqualTo(8);
        assertThat(run.getFailedToolCalls()).isEqualTo(1);
        assertThat(run.getModelName()).isEqualTo("test-model");
        assertThat(run.getRounds()).isEqualTo(2);
        assertThat(run.getFinishedAt()).isNotNull();
    }

    @Test
    void childCancellationSettlesDanglingStepsWhileSuccessPreservesTheirUnknownOutcome() {
        AgentRunEntity root = root(messageId);
        AgentRunEntity child = service.startChild(root, "子任务", null);
        streams.sink(child).toolStarted("pending", "read_file", "{}");
        service.finish(child, RunStatus.CANCELLED, "停止", 1);
        var snapshot = streams.recentRuns(projectId, topicId, actor, 20).getFirst();
        assertThat(snapshot.steps()).singleElement().satisfies(step ->
            assertThat(step.status()).isEqualTo(ExecutionStepStatus.CANCELLED));

        AgentRunEntity succeeded = service.startChild(root, "完成的子任务", null);
        streams.sink(succeeded).toolStarted("unknown", "read_file", "{}");
        service.finish(succeeded, RunStatus.SUCCEEDED, "完成", 1);
        snapshot = streams.recentRuns(projectId, topicId, actor, 20).getFirst();
        assertThat(snapshot.steps()).extracting("status")
            .containsExactly(ExecutionStepStatus.CANCELLED, ExecutionStepStatus.UNKNOWN);
    }

    @Test
    void restartFailsInterruptedRunsWithoutInventingSuccessfulToolResults() {
        AgentRunEntity run = root(messageId);
        streams.sink(run).toolStarted("pending", "read_file", "{}");
        service.failInterruptedRuns();
        AgentRunEntity interrupted = service.findById(run.getId());
        assertThat(interrupted.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(interrupted.getResult()).isEqualTo("服务重启，运行已中断");
        assertThat(interrupted.getFinishedAt()).isNotNull();
    }

    private int cancel(String target, Long userId, AgentRunEntity run) {
        return switch (target) {
            case "message" -> service.cancel(userId, projectId, topicId, messageId);
            case "topicAgent" -> service.cancelTopicAgent(userId, projectId, topicId, agentId);
            case "runById" -> service.cancelRun(userId, projectId, run.getId());
            default -> throw new AssertionError(target);
        };
    }

    private AgentRunEntity root(Long trigger) {
        return service.startRoot(agentId, projectId, topicId, trigger, actor, "任务", null);
    }

    private RunStatus status(AgentRunEntity run) {
        return service.findById(run.getId()).getStatus();
    }

    private void messageFrom(Long id, Long sender) {
        MessageResponse message = new MessageResponse(null, null, null, null, null, sender.toString(), null, null, null, null, null, null);
        when(messages.getParticipantMessage(any(), org.mockito.ArgumentMatchers.eq(projectId),
            org.mockito.ArgumentMatchers.eq(topicId), org.mockito.ArgumentMatchers.eq(id))).thenReturn(message);
    }
}
