package qg.qgent.harness.controller;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.common.web.RequestIdFilter;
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
    public ApiResponse<?> cancel(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @PathVariable Long messageId,
        HttpServletRequest request) {
        return ApiResponse.ok(
            Map.of("cancelledRuns", runs.cancel(actor, projectId, topicId, messageId)),
            (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }

    @PostMapping("/api/v1/projects/{projectId}/topics/{topicId}/agents/{agentId}/cancel")
    public ApiResponse<?> cancelAgent(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        @PathVariable Long agentId,
        HttpServletRequest request) {
        return ApiResponse.ok(
            Map.of("cancelledRuns", runs.cancelTopicAgent(actor, projectId, topicId, agentId)),
            (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }

    @PostMapping("/api/v1/projects/{projectId}/agent-runs/{runId}/cancel")
    public ApiResponse<?> cancelRun(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long runId,
        HttpServletRequest request) {
        return ApiResponse.ok(
            Map.of("cancelledRuns", runs.cancelRun(actor, projectId, runId)),
            (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }
}
