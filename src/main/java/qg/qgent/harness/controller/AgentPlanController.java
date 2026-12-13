package qg.qgent.harness.controller;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.harness.dto.AgentPlanResponse;
import qg.qgent.harness.service.AgentPlanService;

import java.util.List;

/**
 * 会话内 Agent 当前计划的只读查询接口（Topic 与私聊共用 topicId）。
 */
@RestController
@RequiredArgsConstructor
public class AgentPlanController {
    private final AgentPlanService plans;

    @GetMapping("/api/v1/projects/{projectId}/agent-plans")
    public ApiResponse<List<AgentPlanResponse>> list(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @RequestParam Long topicId,
        HttpServletRequest request) {
        return ApiResponse.ok(
            plans.listPlans(userId, projectId, topicId),
            (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }

    @GetMapping("/api/v1/projects/{projectId}/agent-plans/{agentId}")
    public ApiResponse<AgentPlanResponse> get(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long agentId,
        @RequestParam Long topicId,
        HttpServletRequest request) {
        return ApiResponse.ok(
            plans.getPlan(userId, projectId, topicId, agentId),
            (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }
}
