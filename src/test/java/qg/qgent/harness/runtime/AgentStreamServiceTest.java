package qg.qgent.harness.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import qg.qgent.chat.entity.ChatGroupEntity;
import qg.qgent.chat.service.GroupService;
import qg.qgent.harness.dto.AgentRunSnapshot;
import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.AgentRunToolEntity;
import qg.qgent.harness.entity.FailureCode;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.support.TestIds;
import tools.jackson.databind.json.JsonMapper;

class AgentStreamServiceTest {
    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final AgentRunToolMapper toolRuns = mock(AgentRunToolMapper.class);
    private final GroupService groups = mock(GroupService.class);
    private final RealtimeHub realtime = mock(RealtimeHub.class);
    private final AgentStreamService service = new AgentStreamService(runs, toolRuns, groups, realtime);
    private final List<AgentRunToolEntity> toolRows = new CopyOnWriteArrayList<>();

    {
        when(groups.requireGroupMember(any(), any(), any())).thenReturn(new ChatGroupEntity());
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
                if (row.getRunId().equals(runId) && row.getToolCallId().equals(toolCallId)) {
                    row.setState(invocation.getArgument(2));
                    row.setOutput(invocation.getArgument(3));
                    row.setFinishedAt(invocation.getArgument(4));
                }
            }
            return null;
        }).when(toolRuns).finish(any(), any(), any(), any(), any());
    }

    @Test
    void broadcastsOnlyActivityAndTextToTheGroupMembers() {
        AgentRunEntity run = run();
        Long member = TestIds.next();
        when(groups.memberUserIds(run.getGroupId())).thenReturn(Set.of(member));
        RunStreamSink sink = service.sink(run);
        sink.roundStarted();
        sink.delta("正在检查仓库结构。");
        sink.toolStarted("call-a", "run_command", "{\"cmd\":\"ls\"}");
        sink.toolFinished("call-a", "run_command", true, "{\"ok\":true}");
        sink.roundStarted();
        sink.delta("最终答复。");
        run.setStatus(RunStatus.SUCCEEDED);
        run.setRounds(2);
        sink.finished();

        verify(realtime, org.mockito.Mockito.atLeastOnce())
                .broadcastToUsers(eq(Set.of(member)), any(RealtimeFrame.class));
        List<RealtimeFrame> frames = frames();
        assertThat(frames).extracting(RealtimeFrame::type)
                .containsOnly("agent-run.updated", "agent-run.delta");
        assertThat(frames).allSatisfy(frame -> {
            assertThat(frame.scope()).isEqualTo("project");
            assertThat(frame.projectId()).isEqualTo(run.getProjectId().toString());
            assertThat(frame.groupId()).isEqualTo(run.getGroupId().toString());
            assertThat(frame.resourceId()).isEqualTo(run.getId().toString());
            assertThat(frame.payload()).doesNotContainKeys(
                    "toolCallId", "tool", "tools", "input", "output", "phase", "arguments");
        });
        assertThat(updatesOf(run)).extracting(value -> value.get("activity"))
                .containsExactly("正在思考…", "running command…", "正在思考…", "正在思考…", null);
        assertThat(updatesOf(run).get(1)).containsEntry("clearText", true);
        assertThat(frames.getLast().payload())
                .containsEntry("status", "SUCCEEDED").containsEntry("rounds", 2)
                .containsEntry("activity", null);
        assertThat(frames.stream().filter(frame -> "agent-run.delta".equals(frame.type())))
                .extracting(frame -> frame.payload().get("text")).contains("最终答复。");
    }

    @Test
    void clearsBothFlushedAndPendingTransitionTextButKeepsOtherRounds() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.roundStarted();
        sink.delta("上一轮正文。".repeat(40));
        sink.roundStarted();
        sink.delta("过渡文字".repeat(60));
        sink.delta("尚未推送的过渡文字");
        sink.toolStarted("call-1", "read_file", "private input");

        AgentRunSnapshot snapshot = recent(run);
        assertThat(snapshot.getSegments()).containsExactly(
                new AgentRunSnapshot.Segment(1, "上一轮正文。".repeat(40)));
        assertThat(updatesOf(run).getLast()).containsEntry("clearText", true)
                .containsEntry("round", 2).containsEntry("activity", "正在查看文件…");
        sink.toolFinished("call-1", "read_file", true, "private output");
        sink.roundStarted();
        sink.delta("最终正文".repeat(60));
        assertThat(recent(run).getSegments()).containsExactly(
                new AgentRunSnapshot.Segment(1, "上一轮正文。".repeat(40)),
                new AgentRunSnapshot.Segment(3, "最终正文".repeat(60)));
        assertThat(JsonMapper.builder().build().writeValueAsString(recent(run)))
                .doesNotContain("tools", "private input", "private output", "过渡文字");
        verify(toolRuns, never()).byRunIds(any());
    }

    @Test
    void latestRunningToolWinsAndFinishingItRestoresThePreviousActivity() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.toolStarted("read", "read_file", null);
        sink.toolStarted("command", "run_command", null);
        assertThat(recent(run).getActivity()).isEqualTo("running command…");
        sink.toolFinished("command", "run_command", true, null);
        assertThat(recent(run).getActivity()).isEqualTo("正在查看文件…");
        sink.toolStarted("read-again", "glob_files", null);
        int updates = updatesOf(run).size();
        sink.toolFinished("read", "read_file", true, null);
        assertThat(updatesOf(run)).hasSize(updates);
        sink.toolFinished("read-again", "glob_files", true, null);
        assertThat(recent(run).getActivity()).isEqualTo("正在思考…");
        assertThat(updatesOf(run).getLast()).containsEntry("activity", "正在思考…");
    }

    @ParameterizedTest
    @CsvSource({
        "run_command,running command…", "command_output,running command…",
        "read_project_memory,正在查找记忆…", "read_group_memory,正在查找记忆…",
        "read_agent_memory,正在查找记忆…", "read_other_group_memory,正在查找记忆…",
        "search_chat_history,正在查找记忆…", "read_chat_message,正在查找记忆…",
        "list_other_groups,正在查找记忆…", "search_other_group_chat_history,正在查找记忆…",
        "read_other_group_chat_message,正在查找记忆…",
        "edit_project_memory,正在更新记忆…", "write_project_memory,正在更新记忆…",
        "edit_group_memory,正在更新记忆…", "write_group_memory,正在更新记忆…",
        "edit_agent_memory,正在更新记忆…", "write_agent_memory,正在更新记忆…",
        "read_file,正在查看文件…", "glob_files,正在查看文件…", "search_code,正在查看文件…",
        "read_attachment,正在查看文件…", "activate_skill,正在查看文件…",
        "write_file,正在修改文件…", "edit_file,正在修改文件…", "apply_patch,正在修改文件…",
        "github_list_repositories,正在访问 GitHub…", "github_list_pull_requests,正在访问 GitHub…",
        "github_get_pull_request,正在访问 GitHub…", "github_list_issues,正在访问 GitHub…",
        "github_get_issue,正在访问 GitHub…", "github_request,正在访问 GitHub…",
        "github_push,正在访问 GitHub…", "github_git,正在访问 GitHub…",
        "unknown_tool,正在思考…", "mcp__server__read_file,正在思考…"
    })
    void mapsToolActivityWithoutExposingTheTool(String tool, String activity) {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.toolStarted("call", tool, "secret");
        assertThat(recent(run).getActivity()).isEqualTo(activity);
        assertThat(updatesOf(run).getLast()).containsEntry("activity", activity);
        sink.toolFinished("call", tool, true, "secret");
        assertThat(recent(run).getActivity()).isEqualTo("正在思考…");
    }

    @Test
    void deltaPushesTheFrameAsSoonAsTheFlushThresholdIsReached() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.roundStarted();
        sink.delta("a".repeat(200));
        List<RealtimeFrame> deltas = frames().stream()
                .filter(frame -> "agent-run.delta".equals(frame.type())).toList();
        assertThat(deltas).hasSize(1);
        assertThat(deltas.getFirst().payload()).containsEntry("runId", run.getId().toString())
                .containsEntry("round", 1).containsEntry("seq", 1L)
                .containsEntry("text", "a".repeat(200));
    }

    @Test
    void snapshotKeepsSequenceAndRoundAcrossChildResume() {
        AgentRunEntity root = run();
        service.sink(root);
        AgentRunEntity run = childOf(root);
        RunStreamSink sink = service.sink(run);
        sink.roundStarted();
        sink.delta("a".repeat(200));
        assertThat(recent(run).getSeq()).isEqualTo(1);
        run.setStatus(RunStatus.SUCCEEDED);
        run.setResult("a");
        run.setRounds(1);
        sink.finished();
        AgentRunSnapshot finished = recent(run);
        assertThat(finished.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(finished.getResult()).isEqualTo("a");
        assertThat(finished.getRound()).isEqualTo(1);
        assertThat(finished.getSegments()).isEmpty();
        assertThat(finished.getActivity()).isNull();

        run.setStatus(RunStatus.RUNNING);
        RunStreamSink resumed = service.sink(run);
        resumed.roundStarted();
        resumed.delta("b".repeat(200));
        AgentRunSnapshot afterResume = recent(run);
        assertThat(afterResume.getRound()).isEqualTo(2);
        assertThat(afterResume.getSeq()).isEqualTo(2);
        assertThat(afterResume.getRevision()).isGreaterThan(finished.getRevision());
        assertThat(afterResume.getSegments()).containsExactly(
                new AgentRunSnapshot.Segment(2, "b".repeat(200)));
    }

    @Test
    void snapshotsExposeCacheHitRateForZeroAndPositiveUsage() {
        AgentRunEntity cached = run();
        cached.setStatus(RunStatus.SUCCEEDED);
        cached.setPromptTokens(200L);
        cached.setCachedTokens(150L);
        AgentRunEntity uncached = run();
        uncached.setStatus(RunStatus.SUCCEEDED);
        when(runs.selectList(any())).thenReturn(List.of(cached, uncached));
        assertThat(service.recentRuns(cached.getProjectId(), cached.getGroupId(), TestIds.next(), 20))
                .extracting(AgentRunSnapshot::getPromptTokens, AgentRunSnapshot::getCachedTokens,
                        AgentRunSnapshot::getCacheHitRate)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(200L, 150L, 0.75),
                        org.assertj.core.groups.Tuple.tuple(0L, 0L, 0.0));
    }

    @Test
    void firstRoundIsReservedAsOneAndLoopDoesNotDuplicateIt() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.roundStarted();
        assertThat(updatesOf(run)).hasSize(1);
        assertThat(updatesOf(run).getFirst()).containsEntry("round", 1)
                .containsEntry("revision", 1L).containsEntry("activity", "正在思考…");
        sink.roundStarted();
        assertThat(updatesOf(run)).hasSize(2);
        assertThat(updatesOf(run).getLast()).containsEntry("round", 2).containsEntry("revision", 2L);
    }

    @Test
    void everyStateChangeCarriesAStrictlyIncreasingRevision() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        AgentRunSnapshot started = recent(run);
        sink.toolStarted("call", "run_command", null);
        AgentRunSnapshot toolStarted = recent(run);
        sink.toolFinished("call", "run_command", true, null);
        AgentRunSnapshot toolFinished = recent(run);
        assertThat(toolStarted.getRevision()).isGreaterThan(started.getRevision());
        assertThat(toolFinished.getRevision()).isGreaterThan(toolStarted.getRevision());
        sink.delta("a".repeat(200));
        run.setStatus(RunStatus.SUCCEEDED);
        sink.finished();
        assertThat(frames().stream()
                .map(frame -> ((Number) frame.payload().get("revision")).longValue()).toList())
                .isSorted().doesNotHaveDuplicates();
    }

    @Test
    void cancellationOverridesToolActivityUntilTheTerminalEvent() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.toolStarted("call", "run_command", null);
        service.statusChanged(run.getId(), RunStatus.CANCELLING);
        assertThat(updatesOf(run).getLast()).containsEntry("status", "CANCELLING")
                .containsEntry("activity", "正在停止…");
        run.setStatus(RunStatus.CANCELLING);
        assertThat(recent(run).getActivity()).isEqualTo("正在停止…");
        sink.toolFinished("call", "run_command", true, null);
        sink.roundStarted();
        assertThat(updatesOf(run).getLast()).containsEntry("activity", "正在停止…");
        sink.delta("a".repeat(200));
        assertThat(frames().getLast().payload()).containsEntry("status", "CANCELLING");
        run.setStatus(RunStatus.CANCELLED);
        sink.finished();
        assertThat(updatesOf(run).getLast()).containsEntry("status", "CANCELLED")
                .containsEntry("activity", null);
        assertThat(recent(run).getActivity()).isNull();
    }

    @Test
    void snapshotsMapStatusWithoutALiveRun() {
        AgentRunEntity run = run();
        assertThat(recent(run).getActivity()).isEqualTo("正在思考…");
        run.setStatus(RunStatus.CANCELLING);
        assertThat(recent(run).getActivity()).isEqualTo("正在停止…");
        run.setStatus(RunStatus.FAILED);
        run.setFailureCode(FailureCode.UPSTREAM_TIMEOUT);
        AgentRunSnapshot snapshot = recent(run);
        assertThat(snapshot.getStatus()).isEqualTo("FAILED");
        assertThat(snapshot.getFailureCode()).isEqualTo("UPSTREAM_TIMEOUT");
        assertThat(snapshot.getActivity()).isNull();
    }

    @Test
    void keepsToolDetailsInStorageAfterTheLiveRunIsCleanedUp() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.toolStarted("call-1", "run_command", "{\"cmd\":\"ls\"}");
        sink.toolFinished("call-1", "run_command", true, "{\"stdout\":\"a\"}");
        sink.roundStarted();
        sink.roundStarted();
        sink.toolStarted("call-2", "read_file", "{\"path\":\"a.txt\"}");
        run.setStatus(RunStatus.SUCCEEDED);
        sink.finished();
        // 迟到的工具结果仍结算到存储，不再发送实时事件。
        int frameCount = frames().size();
        sink.toolFinished("call-2", "read_file", null, "file contents");
        assertThat(frames()).hasSize(frameCount);
        assertThat(toolRows).hasSize(2);
        AgentRunToolEntity first = toolRows.getFirst();
        assertThat(first.getRunId()).isEqualTo(run.getId());
        assertThat(first.getToolCallId()).isEqualTo("call-1");
        assertThat(first.getTool()).isEqualTo("run_command");
        assertThat(first.getRound()).isEqualTo(1);
        assertThat(first.getState()).isEqualTo("ok");
        assertThat(first.getInput()).isEqualTo("{\"cmd\":\"ls\"}");
        assertThat(first.getOutput()).isEqualTo("{\"stdout\":\"a\"}");
        assertThat(first.getStartedAt()).isNotNull();
        assertThat(first.getFinishedAt()).isAfterOrEqualTo(first.getStartedAt());
        AgentRunToolEntity second = toolRows.getLast();
        assertThat(second.getTool()).isEqualTo("read_file");
        assertThat(second.getRound()).isEqualTo(2);
        assertThat(second.getState()).isEqualTo("done");
        assertThat(second.getInput()).isEqualTo("{\"path\":\"a.txt\"}");
        assertThat(second.getOutput()).isEqualTo("file contents");
        assertThat(second.getStartedAt()).isNotNull();
        assertThat(second.getFinishedAt()).isAfterOrEqualTo(second.getStartedAt());
        assertThat(JsonMapper.builder().build().writeValueAsString(recent(run)))
                .doesNotContain("tools", "call-1", "call-2", "stdout", "file contents");
        verify(toolRuns, never()).byRunIds(any());
    }

    @Test
    void preservesToolTextAndNameLimitsInStorage() {
        AgentRunEntity run = run();
        RunStreamSink sink = service.sink(run);
        sink.toolStarted("call", "t".repeat(80), "x".repeat(2500));
        sink.toolFinished("call", "t".repeat(80), false, "y".repeat(2500));
        AgentRunToolEntity tool = toolRows.getFirst();
        assertThat(tool.getTool()).isEqualTo("t".repeat(64));
        assertThat(tool.getState()).isEqualTo("failed");
        assertThat(tool.getInput()).isEqualTo("x".repeat(2000) + "…");
        assertThat(tool.getOutput()).isEqualTo("y".repeat(2000) + "…");
    }

    @Test
    void memberLookupFailureKeepsTheRunAndPublishesNoAudience() {
        AgentRunEntity run = run();
        when(groups.memberUserIds(run.getGroupId()))
                .thenThrow(new IllegalStateException("group removed"));
        RunStreamSink sink = service.sink(run);
        sink.delta("a");
        run.setStatus(RunStatus.SUCCEEDED);
        sink.finished();
        verify(realtime, org.mockito.Mockito.atLeastOnce())
                .broadcastToUsers(eq(Set.of()), any(RealtimeFrame.class));
        assertThat(recent(run).getStatus()).isEqualTo("SUCCEEDED");
    }

    private AgentRunSnapshot recent(AgentRunEntity run) {
        when(runs.selectList(any())).thenReturn(List.of(run));
        return service.recentRuns(run.getProjectId(), run.getGroupId(), TestIds.next(), 20).getFirst();
    }

    private List<RealtimeFrame> frames() {
        ArgumentCaptor<RealtimeFrame> sent = ArgumentCaptor.forClass(RealtimeFrame.class);
        verify(realtime, org.mockito.Mockito.atLeastOnce()).broadcastToUsers(any(), sent.capture());
        return sent.getAllValues();
    }

    private List<Map<String, Object>> updatesOf(AgentRunEntity run) {
        return frames().stream().filter(frame -> "agent-run.updated".equals(frame.type()))
                .map(RealtimeFrame::payload)
                .filter(value -> run.getId().toString().equals(value.get("runId"))).toList();
    }

    private AgentRunEntity childOf(AgentRunEntity root) {
        AgentRunEntity child = run();
        child.setProjectId(root.getProjectId());
        child.setGroupId(root.getGroupId());
        child.setAgentId(root.getAgentId());
        child.setTriggerMessageId(root.getTriggerMessageId());
        child.setParentRunId(root.getId());
        return child;
    }

    private AgentRunEntity run() {
        AgentRunEntity run = new AgentRunEntity();
        run.setId(TestIds.next());
        run.setProjectId(TestIds.next());
        run.setGroupId(TestIds.next());
        run.setAgentId(TestIds.next());
        run.setTriggerMessageId(TestIds.next());
        run.setStatus(RunStatus.RUNNING);
        run.setRounds(0);
        run.setPromptTokens(0L);
        run.setCachedTokens(0L);
        run.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        return run;
    }
}
