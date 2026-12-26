package qg.qgent.harness.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.harness.service.AgentRunService;

import java.util.Map;

/**
 * 将聊天中的停止请求适配到根运行取消，授权由执行生命周期服务核对。
 */
@RestController
@RequiredArgsConstructor
public class AgentCancellationController {
    private final AgentRunService runs;

    @PostMapping("/api/v1/projects/{projectId}/topics/{topicId}/messages/{messageId}/cancel-agent")
    public ApiResponse<Map<String, Integer>> cancel(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @PathVariable Long messageId) {
        return ApiResponse.ok(
            Map.of("cancelledRuns", runs.cancel(actor, projectId, topicId, messageId)));
    }

    @PostMapping("/api/v1/projects/{projectId}/topics/{topicId}/agents/{agentId}/cancel")
    public ApiResponse<Map<String, Integer>> cancelAgent(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @PathVariable Long agentId) {
        return ApiResponse.ok(
            Map.of("cancelledRuns", runs.cancelTopicAgent(actor, projectId, topicId, agentId)));
    }

    @PostMapping("/api/v1/projects/{projectId}/agent-runs/{runId}/cancel")
    public ApiResponse<Map<String, Integer>> cancelRun(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long runId) {
        return ApiResponse.ok(
            Map.of("cancelledRuns", runs.cancelRun(actor, projectId, runId)));
    }
}
