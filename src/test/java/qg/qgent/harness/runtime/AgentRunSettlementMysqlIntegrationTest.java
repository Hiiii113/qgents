package qg.qgent.harness.runtime;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.TransientDataAccessResourceException;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.mcp.tool.McpToolCallbacks;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.IsolatedMysql;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentRunSettlementMysqlIntegrationTest extends AgentChatTestSupport {
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void childTerminalWriteFailureSettlesTurnAndReleasesRootWorkspace(int failures) throws Exception {
        try (var db = new IsolatedMysql()) {
            var runs = runService(db);
            var childId = new AtomicReference<Long>();
            var attempts = new AtomicInteger();
            doAnswer(invocation -> {
                AgentRunEntity child = invocation.getArgument(0);
                childId.set(child.getId());
                if (attempts.incrementAndGet() <= failures) {
                    throw new TransientDataAccessResourceException("child terminal write unavailable");
                }
                return invocation.callRealMethod();
            }).when(runs).finish(any(), any(), any(), anyInt());

            Long actor = 1L, project = 2L, topic = 3L;
            var model = model();
            var calls = new AtomicInteger();
            when(model.streamAttempt(any(), any(), any())).thenAnswer(invocation -> {
                ModelClient.Request request = invocation.getArgument(0);
                if (childPrompt(request)) return reply("child result");
                return switch (calls.incrementAndGet()) {
                    case 1 -> toolCall("write_file", "{\"path\":\"README.md\",\"content\":\"test\"}");
                    case 2 -> toolCall("start_subagent", "{\"instruction\":\"child task\"}");
                    default -> reply("root result");
                };
            });
            var fixture = fixture(model, actor, project, topic, null, childExecutor, 4,
                mock(McpToolCallbacks.class), runs);
            Long workspace = prepareWorkspace(fixture, project, topic);
            var task = AgentChatService.TaskRun.forTask(fixture.agentId(), project, topic, actor, false);
            var future = rootExecutor.submit(() -> fixture.service().runTask(task, "root task"));
            var result = future.get(5, TimeUnit.SECONDS);

            assertThat(attempts.get()).isEqualTo(2);
            var child = runs.findById(childId.get());
            assertThat(child.getStatus()).isEqualTo(failures == 1 ? RunStatus.FAILED : RunStatus.RUNNING);
            if (failures == 1) assertThat(child.getRounds()).isEqualTo(1);
            var root = runs.findById(result.runId());
            assertThat(root.getStatus()).isEqualTo(failures == 1 ? RunStatus.SUCCEEDED : RunStatus.FAILED);
            assertThat(root.getFinishedAt()).isNotNull();
            verify(fixture.sessions()).release(workspace, result.runId());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptedCancellationSurvivesRunStartupAndWorkspaceSelection(boolean duringWorkspace) throws Exception {
        try (var db = new IsolatedMysql()) {
            var runs = runService(db);
            var paused = new CountDownLatch(1);
            var resume = new CompletableFuture<Void>();
            var id = new AtomicReference<Long>();
            doAnswer(invocation -> {
                AgentRunEntity run = (AgentRunEntity) invocation.callRealMethod();
                id.set(run.getId());
                if (!duringWorkspace) {
                    paused.countDown();
                    resume.orTimeout(5, TimeUnit.SECONDS).join();
                }
                return run;
            }).when(runs).startRoot(any(), any(), any(), any(), any(), any(), any());
            if (duringWorkspace) {
                doAnswer(invocation -> {
                    paused.countDown();
                    resume.orTimeout(5, TimeUnit.SECONDS).join();
                    return invocation.callRealMethod();
                }).when(runs).updateWorkspace(any(), any());
            }

            var model = model();
            when(model.modelName()).thenReturn("settlement-model");
            when(model.streamAttempt(any(), any(), any()))
                .thenReturn(toolCall("write_file", "{\"path\":\"README.md\",\"content\":\"test\"}"), reply("done"));
            Long actor = 1L, project = 2L, topic = 3L;
            var fixture = fixture(model, actor, project, topic, null, childExecutor, 4,
                mock(McpToolCallbacks.class), runs);
            Long workspace = prepareWorkspace(fixture, project, topic);
            var task = AgentChatService.TaskRun.forTask(fixture.agentId(), project, topic, actor, false);
            var future = rootExecutor.submit(() -> fixture.service().runTask(task, "root task"));
            try {
                assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(runs.findById(id.get()).getModelName()).isEqualTo("settlement-model");
                assertThat(runs.cancelRoot(id.get())).isEqualTo(1);
            } finally {
                resume.complete(null);
            }

            assertThat(future.get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
            var saved = runs.findById(id.get());
            assertThat(saved.getStatus()).isEqualTo(RunStatus.CANCELLED);
            assertThat(saved.getWorkspaceId()).isEqualTo(duringWorkspace ? workspace : null);
            verify(model, times(duringWorkspace ? 1 : 0)).streamAttempt(any(), any(), any());
        }
    }

    private AgentRunService runService(IsolatedMysql db) {
        var session = db.transactionalSession(AgentRunMapper.class, AgentRunToolMapper.class);
        return spy(new AgentRunService(session.getMapper(AgentRunMapper.class),
            session.getMapper(AgentRunToolMapper.class), mock(MessageService.class), mock(TopicService.class),
            mock(ProjectAccessService.class), mock(AgentStreamService.class)));
    }

    private Long prepareWorkspace(Fixture fixture, Long project, Long topic) {
        var workspace = workspace(project, topic);
        when(fixture.workspaces().findByTopic(project, topic)).thenReturn(Optional.empty());
        when(fixture.workspaces().ensureForTopic(project, topic)).thenReturn(workspace);
        when(fixture.workspaces().require(project, workspace.getId())).thenReturn(workspace);
        when(fixture.codeAccess().writeFile(any(), anyString(), anyString())).thenReturn(ToolOutput.ok("wrote"));
        return workspace.getId();
    }
}
