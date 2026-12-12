package qg.qgent.memory.controller;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.common.web.RequestIdFilter;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.memory.dto.ProjectMemoryResponse;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;

/**
 * 记忆接口：项目 memory.md 与每个 Topic的Topic 记忆都存放在项目目录；项目记忆只在管理员确认后由 Agent 写入，
 * Topic 记忆由后台提炼维护，Topic 内 Agent 可直接读取和修正。
 */
@RestController
@RequestMapping("/api/v1")
public class MemoryController {

    private final ProjectMemoryService memories;
    private final TopicMemoryService groupMemories;

    public MemoryController(ProjectMemoryService memories, TopicMemoryService groupMemories) {
        this.memories = memories;
        this.groupMemories = groupMemories;
    }

    @Operation(summary = "读取项目长期记忆", description = "返回 memory.md 全文和最后修改时间；项目成员均可读取。")
    @GetMapping("/projects/{projectId}/memory")
    public ApiResponse<ProjectMemoryResponse> get(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        HttpServletRequest request) {
        return ok(memories.get(userId, projectId), request);
    }

    @Operation(summary = "读取Topic记忆", description = "仅项目管理员且属于来源 Topic时可读；Topic 记忆由后台提炼维护，Topic 内 Agent 可直接读取和修正。")
    @GetMapping("/projects/{projectId}/topics/{topicId}/memory")
    public ApiResponse<TopicMemoryResponse> getTopic(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long projectId,
        @PathVariable Long topicId,
        HttpServletRequest request) {
        return ok(groupMemories.get(userId, projectId, topicId), request);
    }

    private <T> ApiResponse<T> ok(T data, HttpServletRequest request) {
        return ApiResponse.ok(data, (String) request.getAttribute(RequestIdFilter.ATTRIBUTE));
    }
}
