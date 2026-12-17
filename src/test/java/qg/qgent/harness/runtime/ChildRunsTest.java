package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.model.ModelMessage.UserMessage;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceService;

class ChildRunsTest {

    private static final int NOTIFIED_RESULT_LIMIT = 4000;
    private static final String TRUNCATED_MARKER =
            "\n...[truncated; full result saved in subagent run record]";

    @Test
    void bindingTheLazyConversationWorkspaceSelectsIt() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        Long workspaceId = TestIds.next();
        WorkContext work = new WorkContext(TestIds.next(), projectId, topicId, TestIds.next(), null, TestIds.next(), false);
        ChildRuns.Execution execution = new ChildRuns.Execution(new AgentRunEntity(), null, null);
        WorkspaceService workspaces = mock(WorkspaceService.class);
        WorkspaceEntity conversationWs = new WorkspaceEntity();
        conversationWs.setId(workspaceId);
        conversationWs.setProjectId(projectId);
        conversationWs.setTopicId(topicId);
        when(workspaces.findByTopic(projectId, topicId)).thenReturn(Optional.empty());
        when(workspaces.ensureForTopic(projectId, topicId)).thenReturn(conversationWs);
        when(workspaces.require(projectId, workspaceId)).thenReturn(conversationWs);
        WorkspaceSession session =
                new WorkspaceSession(
                        work,
                        execution,
                        workspaces,
                        mock(SandboxSessionManager.class),
                        mock(AgentRunService.class));
        session.ensure();

        assertThat(session.workspaceId()).isEqualTo(workspaceId);
    }

    @Test
    void resumingAStoppedChildAllowsItsCommandsToBeCancelledAgain() {
        Long runId = TestIds.next();
        AgentRunEntity run = new AgentRunEntity();
        run.setId(runId);
        ChildRuns children = children(runId);
        ChildRuns.Execution child = new ChildRuns.Execution(run, null, null);
        assertThat(children.reserve(child)).isTrue();
        child.schedule();
        assertThat(children.requestStop(child)).isTrue();
        assertThat(children.markCommandsCancelled(runId)).isTrue();
        assertThat(children.markCommandsCancelled(runId)).isFalse();
        assertThat(child.beginFinishing()).isTrue();
        run.setStatus(RunStatus.CANCELLED);
        assertThat(children.publishFinish(child)).isTrue();

        assertThat(children.reserveContinuation(child)).isTrue();

        assertThat(children.markCommandsCancelled(runId)).isTrue();
    }

    @Test
    void longChildResultsAreTruncatedInTheParentNotificationButNotInTheRun() {
        Long runId = TestIds.next();
        AgentRunEntity run = new AgentRunEntity();
        run.setId(runId);
        // 让 emoji 的代理对正好落在截断点上。
        int cut = NOTIFIED_RESULT_LIMIT - TRUNCATED_MARKER.length();
        String result = "a".repeat(cut - 1) + "😀" + "尾部内容".repeat(100);
        run.setStatus(RunStatus.SUCCEEDED);
        run.setResult(result);
        ChildRuns children = children(runId);
        ChildRuns.Execution child = new ChildRuns.Execution(run, null, null);
        assertThat(children.reserve(child)).isTrue();
        child.schedule();
        assertThat(child.beginFinishing()).isTrue();

        assertThat(children.publishFinish(child)).isTrue();

        UserMessage notification = (UserMessage) children.updates().drain().getFirst();
        assertThat(notification.text())
                .contains(
                        "<subagent_notification source=\"subagent\" run_id=\""
                                + runId
                                + "\" status=\"SUCCEEDED\">")
                .contains("Subagent " + runId + " finished with status SUCCEEDED.")
                .contains("Result:\n" + "a".repeat(cut - 1) + TRUNCATED_MARKER)
                .endsWith("</subagent_notification>");
        assertThat(notification.text()).doesNotContain("尾部内容");
        assertThat(run.getResult()).isEqualTo(result);
    }

    private ChildRuns children(Long runId) {
        return new ChildRuns(
                runId,
                1,
                Runnable::run,
                mock(AgentRunService.class),
                new RunLifecycle(
                        mock(AgentRunService.class),
                        mock(SandboxSessionManager.class),
                        new WorkContext(null, null, null, null, null, runId, false)),
                () -> false,
                mock(AgentLoop.class),
                child -> List.of(),
                child -> RunStreamSink.NONE);
    }

    @Test
    void readingStatusTruncatesTheResultLikeCompletionNotifications() {
        Long runId = TestIds.next();
        AgentRunEntity run = new AgentRunEntity();
        run.setId(runId);
        run.setStatus(RunStatus.SUCCEEDED);
        run.setResult("r".repeat(NOTIFIED_RESULT_LIMIT + 100));
        ChildRuns children = children(runId);
        ChildRuns.Execution child = new ChildRuns.Execution(run, null, null);
        assertThat(children.reserve(child)).isTrue();

        var status = children.status(runId.toString(), true);

        assertThat(status.isOk()).isTrue();
        assertThat(status.text())
                .contains("Subagent " + runId, "status=SUCCEEDED", "still running", TRUNCATED_MARKER)
                .endsWith(
                        "r".repeat(NOTIFIED_RESULT_LIMIT - TRUNCATED_MARKER.length())
                                + TRUNCATED_MARKER)
                .doesNotContain("\"ok\"");
        // 子运行记录仍保留完整正文。
        assertThat(run.getResult()).hasSize(NOTIFIED_RESULT_LIMIT + 100);
    }

    @Test
    void unexpectedLoopFailureSettlesRoundsAndUsageOnTheChildRun() {
        Long runId = TestIds.next();
        AgentRunEntity run = new AgentRunEntity();
        run.setId(runId);
        run.setParentRunId(TestIds.next());
        run.setStatus(RunStatus.RUNNING);
        AgentRunService runs = mock(AgentRunService.class);
        when(runs.startChild(any(), any(), any())).thenReturn(run);
        AgentLoop loop = mock(AgentLoop.class);
        when(loop.modelName()).thenReturn("deepseek-chat");
        when(loop.run(any(), any(), any(), any(), any(), any()))
                .thenThrow(
                        new LoopFailure(
                                new AgentLoop.Result(
                                        false,
                                        null,
                                        2,
                                        new AgentLoop.Metrics(100, 20, 60, 5, 12L, 900L, 40L, 1, 0),
                                        FailureCode.AGENT_FAILURE),
                                new IllegalStateException("模型不可用")));
        WorkContext work = new WorkContext(null, null, null, null, null, runId, false);
        ChildRuns children =
                new ChildRuns(
                        runId,
                        1,
                        Runnable::run,
                        runs,
                        new RunLifecycle(runs, mock(SandboxSessionManager.class), work),
                        () -> false,
                        loop,
                        child -> List.of(),
                        child -> RunStreamSink.NONE);
        work.children = children;

        var started =
                children.start(
                        run, "检查", null, text -> conversation());

        assertThat(started.isOk()).isTrue();
        assertThat(started.text()).contains("runId=" + runId).doesNotContain("\"ok\"");
        // 异常路径也要把已执行轮次与用量结算到子运行。
        assertThat(run.getPromptTokens()).isEqualTo(100);
        assertThat(run.getCachedTokens()).isEqualTo(60);
        assertThat(run.getModelTimeMs()).isEqualTo(900);
        assertThat(run.getToolCalls()).isEqualTo(1);
        assertThat(run.getFailureCode()).isEqualTo(FailureCode.AGENT_FAILURE);
        verify(runs)
                .finish(
                        eq(run),
                        eq(RunStatus.FAILED),
                        contains("模型不可用"),
                        eq(2));
    }

    private static AgentLoop.Conversation conversation() {
        return new AgentLoop(
                        mock(ModelClient.class), new ObjectMapper(), 1, 1, Duration.ofMinutes(1))
                .conversation("子 Agent", List.of());
    }
}
