package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import qg.qgent.agent.entity.AgentEntity;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.chat.entity.TopicEntity;
import qg.qgent.chat.service.TopicService;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.dto.ExecutionStep;
import qg.qgent.harness.dto.ExecutionStepStatus;
import qg.qgent.harness.dto.PlanStep;
import qg.qgent.harness.dto.PlanStepStatus;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.service.AgentPlanService;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import tools.jackson.databind.json.JsonMapper;

class AgentStreamServiceTest {
    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final AgentRunToolMapper toolRuns = mock(AgentRunToolMapper.class);
    private final TopicService groups = mock(TopicService.class);
    private final RealtimeHub realtime = mock(RealtimeHub.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final WorkspaceMapper workspaces = mock(WorkspaceMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final AgentPlanService plans = mock(AgentPlanService.class);
    private final AgentStreamService service =
        new AgentStreamService(runs, toolRuns, groups, realtime, agents, workspaces, access, plans);
    private final List<AgentRunToolEntity> toolRows = new CopyOnWriteArrayList<>();

    {
        when(groups.requireTopicMember(any(), any(), any())).thenReturn(new TopicEntity());
        when(toolRuns.insert(any(AgentRunToolEntity.class)))
            .thenAnswer(invocation -> {
                AgentRunToolEntity row = invocation.getArgument(0);
                row.setId((long) toolRows.size() + 1);
                toolRows.add(row);
                return 1;
            });
        doAnswer(invocation -> {
            Long runId = invocation.getArgument(0);
            String toolCallId = invocation.getArgument(1);
            for (AgentRunToolEntity row : toolRows) {
                if (row.getRunId().equals(runId)
                        && row.getToolCallId().equals(toolCallId)
                        && AgentRunToolEntity.STATE_RUNNING.equals(row.getState())) {
                    row.setState(invocation.getArgument(2));
                    row.setErrorCode(invocation.getArgument(3));
                    row.setOutput(invocation.getArgument(4));
                    row.setFinishedAt(invocation.getArgument(5));
                }
            }
            return null;
        }).when(toolRuns).finish(any(), any(), any(), any(), any(), any());
    }

    @Test
    void neverEmitsDeltaOrClearTextAndHidesRawToolPayloads() {
        AgentRunEntity run = run();
        Long member = TestIds.next();
        when(groups.memberUserIds(run.getTopicId())).thenReturn(Set.of(member));
        stubAgent(run.getAgentId(), "后端 Agent");

        RunStreamSink sink = service.sink(run);
        sink.roundStarted();
        sink.delta("过渡文字不应该进入消息流".repeat(30));
        sink.toolStarted("call-1", "read_file", "{\"path\":\"src/Secret.java\",\"token\":\"sk-secret\"}");
        sink.toolFinished("call-1", "read_file", "failed", "FILE_NOT_FOUND", "{\"error\":\"raw secret output\"}");
        sink.toolStarted("call-2", "read_file", "{\"path\":\"src/Secret.java\"}");
        sink.toolFinished("call-2", "read_file", "ok", null, "{\"content\":\"private code\"}");
        sink.toolStarted("call-3", "custom_neutral", "{\"raw\":\"hidden\"}");
        sink.toolFinished("call-3", "custom_neutral", "done", null, "plain text output");
        sink.toolStarted("call-4", "run_command", "{\"command\":[\"git\",\"status\"]}");
        sink.toolFinished("call-4", "run_command", "cancelled", null, "cancelled");
        sink.toolStarted("call-5", "write_file", "{\"path\":\"src/Big.java\",\"content\":\"truncated…");
        sink.toolFinished("call-5", "write_file", "ok", null, "{\"ok\":true}");

        AgentRunSnapshot active = recent(run, run.getCreatedBy());
        assertThat(active.agentName()).isEqualTo("后端 Agent");
        assertThat(active.steps())
            .extracting(ExecutionStep::summary, ExecutionStep::status, ExecutionStep::fromSubagent)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("读取文件 Secret.java", ExecutionStepStatus.FAILED, false),
                org.assertj.core.groups.Tuple.tuple("读取文件 Secret.java", ExecutionStepStatus.SUCCEEDED, false),
                org.assertj.core.groups.Tuple.tuple("执行工具", ExecutionStepStatus.UNKNOWN, false),
                org.assertj.core.groups.Tuple.tuple("运行 git status", ExecutionStepStatus.CANCELLED, false),
                org.assertj.core.groups.Tuple.tuple("写入文件", ExecutionStepStatus.SUCCEEDED, false));
        // 迟到的同 callId 再次开始不能让已结束步骤回退到 RUNNING。
        sink.toolStarted("call-1", "read_file", "{\"path\":\"src/Secret.java\"}");
        assertThat(recent(run, run.getCreatedBy()).steps().getFirst().status())
            .isEqualTo(ExecutionStepStatus.FAILED);

        String serializedActive = JsonMapper.builder().build().writeValueAsString(active);
        assertThat(serializedActive)
            .doesNotContain("sk-secret", "raw secret output", "private code", "plain text output", "过渡文字");
        run.setStatus(RunStatus.SUCCEEDED);
        run.setRounds(2);
        run.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));
        sink.finished();

        List<RealtimeFrame> frames = frames();
        assertThat(frames).extracting(RealtimeFrame::type).containsOnly("agent-run.updated");
        assertThat(frames).allSatisfy(frame -> {
            assertThat(frame.payload())
                .doesNotContainKeys("clearText", "segments", "seq", "input", "output", "arguments", "canCancel");
        });
        assertThat(frames.stream().map(f -> ((Number) f.payload().get("revision")).longValue()).toList())
            .isSorted()
            .doesNotHaveDuplicates();

        // 运行结束后不返回工作区或执行步骤。
        AgentRunSnapshot finished = recent(run, run.getCreatedBy());
        assertThat(finished.status()).isEqualTo("SUCCEEDED");
        assertThat(finished.activity()).isNull();
        assertThat(finished.workspace()).isNull();
        assertThat(finished.steps()).isEmpty();
    }

    @Test
    void aggregatesSubagentStepsIntoRootRunAndSettlesCancelledChildSteps() {
        AgentRunEntity root = run();
        AgentRunEntity child = childOf(root);
        when(groups.memberUserIds(root.getTopicId())).thenReturn(Set.of(root.getCreatedBy()));

        RunStreamSink rootSink = service.sink(root);
        RunStreamSink childSink = service.sink(child);
        rootSink.toolStarted("root-1", "start_subagent", "{}");
        rootSink.toolFinished("root-1", "start_subagent", "ok", null, "{\"ok\":true}");
        childSink.roundStarted();
        childSink.toolStarted("child-1", "run_command", "{\"command\":[\"mvn\",\"test\"]}");
        childSink.toolFinished("child-1", "run_command", "ok", null, "{\"ok\":true}");
        childSink.toolStarted("child-2", "edit_file", "{\"path\":\"src/App.java\"}");

        AgentRunSnapshot running = recent(root, root.getCreatedBy());
        assertThat(running.activity()).isEqualTo("编辑文件 App.java");
        assertThat(running.steps())
            .extracting(ExecutionStep::summary, ExecutionStep::status, ExecutionStep::fromSubagent)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("派发子任务", ExecutionStepStatus.SUCCEEDED, false),
                org.assertj.core.groups.Tuple.tuple("已运行 mvn test", ExecutionStepStatus.SUCCEEDED, true),
                org.assertj.core.groups.Tuple.tuple("编辑文件 App.java", ExecutionStepStatus.RUNNING, true));

        // 子运行被取消时，悬挂的子步骤转为中性 CANCELLED，根运行本身仍继续运行。
        child.setStatus(RunStatus.CANCELLED);
        childSink.finished();

        AgentRunSnapshot afterChildCancelled = recent(root, root.getCreatedBy());
        assertThat(afterChildCancelled.status()).isEqualTo("RUNNING");
        assertThat(afterChildCancelled.activity()).isEqualTo("正在工作");
        assertThat(afterChildCancelled.steps().getLast().status()).isEqualTo(ExecutionStepStatus.CANCELLED);

        // 所有广播帧均归属根运行，子运行不单独占状态行。
        assertThat(frames())
            .allSatisfy(frame -> assertThat(frame.resourceId()).isEqualTo(root.getId().toString()));
        // 数据库工具明细仍按各自 runId 记录（兼容 #59）。
        assertThat(toolRows)
            .extracting(AgentRunToolEntity::getRunId, AgentRunToolEntity::getToolCallId)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple(root.getId(), "root-1"),
                org.assertj.core.groups.Tuple.tuple(child.getId(), "child-1"),
                org.assertj.core.groups.Tuple.tuple(child.getId(), "child-2"));
    }

    @Test
    void tracksActualWorkspaceAndPlanAdoptionOnlyWhenUsedInCurrentRun() {
        AgentRunEntity root = run();
        when(groups.memberUserIds(root.getTopicId())).thenReturn(Set.of(root.getCreatedBy()));

        RunStreamSink sink = service.sink(root);
        // 刚启动时：未使用工作区，也未采用旧计划。
        AgentRunSnapshot initial = recent(root, root.getCreatedBy());
        assertThat(initial.workspace()).isNull();
        assertThat(initial.planAdopted()).isFalse();
        assertThat(initial.currentPlanStep()).isNull();
        assertThat(initial.planTotalCount()).isZero();
        assertThat(initial.activity()).isEqualTo("正在工作");

        // 使用会话工作区后才出现工作区信息。
        WorkspaceEntity conversationWs = new WorkspaceEntity();
        conversationWs.setId(TestIds.next());
        conversationWs.setProjectId(root.getProjectId());
        conversationWs.setTopicId(root.getTopicId());
        service.workspaceChanged(root.getId(), conversationWs);
        assertThat(recent(root, root.getCreatedBy()).workspace())
            .satisfies(ws -> {
                assertThat(ws.workspaceId()).isEqualTo(conversationWs.getId().toString());
                assertThat(ws.name()).isEqualTo("工作区 #" + conversationWs.getId());
            });

        // 调用 update_plan 后才标记本轮采用计划并输出进度和当前步骤。
        service.planUpdated(
            root.getId(),
            new AgentPlanResponse(
                root.getProjectId().toString(),
                root.getTopicId().toString(),
                root.getAgentId().toString(),
                "后端 Agent",
                null,
                List.of(
                    new PlanStep("分析问题", PlanStepStatus.COMPLETED),
                    new PlanStep("修复接口", PlanStepStatus.IN_PROGRESS),
                    new PlanStep("补齐测试", PlanStepStatus.PENDING)),
                1,
                3,
                1L,
                "2026-12-13T12:00:00Z"));
        AgentRunSnapshot withPlan = recent(root, root.getCreatedBy());
        assertThat(withPlan.planAdopted()).isTrue();
        assertThat(withPlan.currentPlanStep()).isEqualTo("修复接口");
        assertThat(withPlan.planCompletedCount()).isEqualTo(1);
        assertThat(withPlan.planTotalCount()).isEqualTo(3);

        // 清空计划后恢复未采用状态。
        service.planUpdated(
            root.getId(),
            new AgentPlanResponse(
                root.getProjectId().toString(),
                root.getTopicId().toString(),
                root.getAgentId().toString(),
                "后端 Agent",
                null,
                List.of(),
                0,
                0,
                2L,
                "2026-12-13T12:01:00Z"));
        assertThat(recent(root, root.getCreatedBy()).planAdopted()).isFalse();
        assertThat(recent(root, root.getCreatedBy()).currentPlanStep()).isNull();

        root.setStatus(RunStatus.SUCCEEDED);
        sink.finished();
        assertThat(recent(root, root.getCreatedBy()).workspace()).isNull();
        assertThat(recent(root, root.getCreatedBy()).steps()).isEmpty();
    }

    @Test
    void reconstructsActiveRunFromDatabaseAndSeparatesMemberVisibilityFromCancelPermission() {
        AgentRunEntity root = run();
        Long creator = root.getCreatedBy();
        Long ordinaryMember = TestIds.next();
        Long projectAdmin = TestIds.next();
        Long workspaceId = TestIds.next();
        root.setWorkspaceId(workspaceId);
        AgentRunEntity child = childOf(root);

        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setProjectId(root.getProjectId());
        when(workspaces.selectBatchIds(any())).thenReturn(List.of(ws));
        when(runs.selectRecentRoots(root.getProjectId(), root.getTopicId(), true, 20))
            .thenReturn(List.of(root));
        when(runs.selectChildrenByParentIds(List.of(root.getId()))).thenReturn(List.of(child));

        AgentRunToolEntity planTool = new AgentRunToolEntity();
        planTool.setId(1L);
        planTool.setRunId(root.getId());
        planTool.setToolCallId("c1");
        planTool.setTool("update_plan");
        planTool.setState("ok");
        planTool.setStartedAt(LocalDateTime.now(ZoneOffset.UTC));
        planTool.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC));

        AgentRunToolEntity childTool = new AgentRunToolEntity();
        childTool.setId(2L);
        childTool.setRunId(child.getId());
        childTool.setToolCallId("c2");
        childTool.setTool("read_file");
        childTool.setInput("{\"path\":\"README.md\"}");
        childTool.setState("running");
        childTool.setStartedAt(LocalDateTime.now(ZoneOffset.UTC));
        when(toolRuns.byRunIds(any())).thenReturn(List.of(planTool, childTool));
        when(plans.currentPlan(root.getProjectId(), root.getTopicId(), root.getAgentId()))
            .thenReturn(
                new AgentPlanResponse(
                    root.getProjectId().toString(),
                    root.getTopicId().toString(),
                    root.getAgentId().toString(),
                    "后端 Agent",
                    null,
                    List.of(new PlanStep("检查文档", PlanStepStatus.IN_PROGRESS)),
                    0,
                    1,
                    1L,
                    "2026-12-13T12:00:00Z"));
        when(access.isProjectAdmin(root.getProjectId(), projectAdmin)).thenReturn(true);
        when(access.isProjectAdmin(root.getProjectId(), ordinaryMember)).thenReturn(false);

        AgentRunSnapshot forCreator =
            service.recentRuns(root.getProjectId(), root.getTopicId(), creator, 20, true).getFirst();
        AgentRunSnapshot forAdmin =
            service.recentRuns(root.getProjectId(), root.getTopicId(), projectAdmin, 20, true).getFirst();
        AgentRunSnapshot forMember =
            service.recentRuns(root.getProjectId(), root.getTopicId(), ordinaryMember, 20, true).getFirst();

        assertThat(forCreator.canCancel()).isTrue();
        assertThat(forAdmin.canCancel()).isTrue();
        assertThat(forMember.canCancel()).isFalse();
        assertThat(forMember.workspace().name()).isEqualTo("工作区 #" + workspaceId);
        assertThat(forMember.planAdopted()).isTrue();
        assertThat(forMember.currentPlanStep()).isEqualTo("检查文档");
        assertThat(forMember.steps())
            .extracting(ExecutionStep::summary, ExecutionStep::status, ExecutionStep::fromSubagent)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("更新计划", ExecutionStepStatus.SUCCEEDED, false),
                org.assertj.core.groups.Tuple.tuple("读取文件 README.md", ExecutionStepStatus.RUNNING, true));
    }

    @Test
    void cancellationOverridesToolActivityUntilTerminalEvent() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.toolStarted("call", "run_command", "{\"command\":[\"git\",\"status\"]}");
        service.statusChanged(run.getId(), RunStatus.CANCELLING);
        assertThat(updatesOf(run).getLast())
            .containsEntry("status", "CANCELLING")
            .containsEntry("activity", "正在停止…");
        assertThat(recent(run, run.getCreatedBy()).activity()).isEqualTo("正在停止…");

        sink.toolFinished("call", "run_command", "ok", null, null);
        assertThat(updatesOf(run).getLast()).containsEntry("activity", "正在停止…");

        run.setStatus(RunStatus.CANCELLED);
        sink.finished();
        assertThat(updatesOf(run).getLast())
            .containsEntry("status", "CANCELLED")
            .containsEntry("activity", null);
        assertThat(recent(run, run.getCreatedBy()).activity()).isNull();
    }

    @Test
    void snapshotsExposeCacheHitRateFailureCodeAndToolStorageLimits() {
        AgentRunEntity cached = run();
        cached.setStatus(RunStatus.SUCCEEDED);
        cached.setPromptTokens(200L);
        cached.setCachedTokens(150L);
        AgentRunEntity failed = run();
        failed.setStatus(RunStatus.FAILED);
        failed.setFailureCode(FailureCode.UPSTREAM_TIMEOUT);
        when(runs.selectRecentRoots(cached.getProjectId(), cached.getTopicId(), false, 20))
            .thenReturn(List.of(cached, failed));

        List<AgentRunSnapshot> snapshots =
            service.recentRuns(cached.getProjectId(), cached.getTopicId(), cached.getCreatedBy(), 20);
        assertThat(snapshots)
            .extracting(
                AgentRunSnapshot::promptTokens,
                AgentRunSnapshot::cachedTokens,
                AgentRunSnapshot::cacheHitRate,
                AgentRunSnapshot::failureCode)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple(200L, 150L, 0.75, null),
                org.assertj.core.groups.Tuple.tuple(0L, 0L, 0.0, "UPSTREAM_TIMEOUT"));

        AgentRunEntity active = run();
        RunStreamSink sink = service.sink(active);
        sink.toolStarted("call", "t".repeat(80), "x".repeat(2500));
        sink.toolFinished("call", "t".repeat(80), "failed", "E".repeat(80), "y".repeat(2500));
        AgentRunToolEntity stored = toolRows.getFirst();
        assertThat(stored.getTool()).isEqualTo("t".repeat(64));
        assertThat(stored.getState()).isEqualTo("failed");
        assertThat(stored.getErrorCode()).isEqualTo("E".repeat(64));
        assertThat(stored.getInput()).isEqualTo("x".repeat(2000) + "…");
        assertThat(stored.getOutput()).isEqualTo("y".repeat(2000) + "…");

        // 迟到的工具结果在运行结束后仍结算到存储，不再发送实时事件。
        sink.toolStarted("call-late", "read_file", "{\"path\":\"a.txt\"}");
        active.setStatus(RunStatus.SUCCEEDED);
        sink.finished();
        int frameCount = frames().size();
        sink.toolFinished("call-late", "read_file", "done", null, "file contents");
        assertThat(frames()).hasSize(frameCount);
        AgentRunToolEntity late = toolRows.getLast();
        assertThat(late.getToolCallId()).isEqualTo("call-late");
        assertThat(late.getState()).isEqualTo("done");
        assertThat(late.getErrorCode()).isNull();
        assertThat(late.getOutput()).isEqualTo("file contents");
        assertThat(late.getFinishedAt()).isAfterOrEqualTo(late.getStartedAt());
    }

    @Test
    void memberLookupFailureKeepsTheRunAndPublishesNoAudience() {
        AgentRunEntity run = run();
        when(groups.memberUserIds(run.getTopicId()))
            .thenThrow(new DataAccessResourceFailureException("topic lookup failed"));
        RunStreamSink sink = service.sink(run);
        run.setStatus(RunStatus.SUCCEEDED);
        sink.finished();
        verify(realtime, org.mockito.Mockito.atLeastOnce())
            .broadcastToUsers(eq(Set.of()), any(RealtimeFrame.class));
        assertThat(recent(run, run.getCreatedBy()).status()).isEqualTo("SUCCEEDED");
    }

    @Test
    void nextFrameUsesCurrentTopicMembersAfterRevocation() {
        AgentRunEntity run = run();
        Long removed = TestIds.next();
        Set<Long> current = Set.of(run.getCreatedBy());
        Set<Long> original = Set.of(run.getCreatedBy(), removed);
        when(groups.memberUserIds(run.getTopicId())).thenReturn(original, current);

        RunStreamSink sink = service.sink(run);
        sink.toolStarted("call-1", "read_file", "{\"path\":\"notes.txt\"}");

        var order = inOrder(realtime);
        order.verify(realtime).broadcastToUsers(eq(original), any(RealtimeFrame.class));
        order.verify(realtime).broadcastToUsers(eq(current), any(RealtimeFrame.class));
        order.verifyNoMoreInteractions();
    }

    private void stubAgent(Long agentId, String name) {
        AgentEntity entity = new AgentEntity();
        entity.setId(agentId);
        entity.setName(name);
        when(agents.selectById(agentId)).thenReturn(entity);
        when(agents.selectBatchIds(any())).thenReturn(List.of(entity));
    }

    private AgentRunSnapshot recent(AgentRunEntity run, Long userId) {
        when(runs.selectRecentRoots(eq(run.getProjectId()), eq(run.getTopicId()), anyBoolean(), anyInt()))
            .thenReturn(List.of(run));
        return service.recentRuns(run.getProjectId(), run.getTopicId(), userId, 20).getFirst();
    }

    @Test
    void streamsLivePromptTokensAndCacheHitRateAcrossRootAndChildRounds() {
        AgentRunEntity root = run();
        AgentRunEntity child = childOf(root);
        when(runs.selectRecentRoots(root.getProjectId(), root.getTopicId(), false, 20))
            .thenReturn(List.of(root));

        RunStreamSink rootSink = service.sink(root);
        RunStreamSink childSink = service.sink(child);

        rootSink.usageRecorded(1000L, 600L);
        AgentRunSnapshot afterFirst = recent(root, root.getCreatedBy());
        assertThat(afterFirst.promptTokens()).isEqualTo(1000L);
        assertThat(afterFirst.cachedTokens()).isEqualTo(600L);
        assertThat(afterFirst.cacheHitRate()).isEqualTo(0.6);

        childSink.usageRecorded(500L, 150L);
        AgentRunSnapshot afterChild = recent(root, root.getCreatedBy());
        assertThat(afterChild.promptTokens()).isEqualTo(1500L);
        assertThat(afterChild.cachedTokens()).isEqualTo(750L);
        assertThat(afterChild.cacheHitRate()).isEqualTo(0.5);

        Map<String, Object> latestFrame = updatesOf(root).getLast();
        assertThat(latestFrame.get("promptTokens")).isEqualTo(1500L);
        assertThat(latestFrame.get("cachedTokens")).isEqualTo(750L);
        assertThat(latestFrame.get("cacheHitRate")).isEqualTo(0.5);

        root.setStatus(RunStatus.SUCCEEDED);
        root.setPromptTokens(1500L);
        root.setCachedTokens(750L);
        rootSink.finished();

        // 终态后忽略迟到的用量上报
        rootSink.usageRecorded(999L, 999L);
        assertThat(recent(root, root.getCreatedBy()).promptTokens()).isEqualTo(1500L);
    }

    @Test
    void formatsCodingToolSummariesInChineseWithCommandTenseAndRedactsSecrets() {
        assertThat(ToolStepSummary.summary("read_file", "{\"path\":\"src/App.java\"}"))
            .isEqualTo("读取文件 App.java");
        assertThat(ToolStepSummary.summary("edit_file", "{\"path\":\"src/App.java\"}"))
            .isEqualTo("编辑文件 App.java");
        assertThat(ToolStepSummary.summary("write_file", "{\"path\":\"docs/note.md\"}"))
            .isEqualTo("写入文件 note.md");
        assertThat(ToolStepSummary.summary("grep_search", "{\"pattern\":\"AgentLoop\"}"))
            .isEqualTo("搜索代码 AgentLoop");
        assertThat(ToolStepSummary.summary("find_files", "{\"glob\":\"**/*.java\"}"))
            .isEqualTo("查找文件 **/*.java");
        assertThat(
                ToolStepSummary.summary(
                    "run_command",
                    "{\"command\":[\"bash\",\"-lc\",\"git status --short && ls\"]}",
                    ExecutionStepStatus.RUNNING))
            .isEqualTo("正在运行 git status --short && ls");
        assertThat(
                ToolStepSummary.summary(
                    "run_command",
                    "{\"command\":[\"bash\",\"-lc\",\"git status --short && ls\"]}",
                    ExecutionStepStatus.SUCCEEDED))
            .isEqualTo("已运行 git status --short && ls");
        assertThat(
                ToolStepSummary.summary(
                    "run_command",
                    "{\"command\":[\"curl\",\"-H\",\"Authorization: Bearer sk-1234567890\",\"https://user:pass@example.com\"]}",
                    ExecutionStepStatus.SUCCEEDED))
            .doesNotContain("sk-1234567890", "user:pass")
            .startsWith("已运行 curl ");
    }

    private List<RealtimeFrame> frames() {
        ArgumentCaptor<RealtimeFrame> sent = ArgumentCaptor.forClass(RealtimeFrame.class);
        verify(realtime, org.mockito.Mockito.atLeastOnce()).broadcastToUsers(any(), sent.capture());
        return sent.getAllValues();
    }

    private List<Map<String, Object>> updatesOf(AgentRunEntity run) {
        return frames().stream()
            .filter(frame -> "agent-run.updated".equals(frame.type()))
            .map(RealtimeFrame::payload)
            .filter(value -> run.getId().toString().equals(value.get("runId")))
            .toList();
    }

    private AgentRunEntity childOf(AgentRunEntity root) {
        AgentRunEntity child = run();
        child.setProjectId(root.getProjectId());
        child.setTopicId(root.getTopicId());
        child.setAgentId(root.getAgentId());
        child.setTriggerMessageId(root.getTriggerMessageId());
        child.setCreatedBy(root.getCreatedBy());
        child.setParentRunId(root.getId());
        return child;
    }

    private AgentRunEntity run() {
        AgentRunEntity run = new AgentRunEntity();
        run.setId(TestIds.next());
        run.setProjectId(TestIds.next());
        run.setTopicId(TestIds.next());
        run.setAgentId(TestIds.next());
        run.setTriggerMessageId(TestIds.next());
        run.setCreatedBy(TestIds.next());
        run.setStatus(RunStatus.RUNNING);
        run.setRounds(0);
        run.setPromptTokens(0L);
        run.setCachedTokens(0L);
        run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        return run;
    }
}
