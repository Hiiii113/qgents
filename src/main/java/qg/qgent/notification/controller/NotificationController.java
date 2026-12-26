package qg.qgent.notification.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.notification.dto.NotificationResponse;

import java.util.List;
import java.util.Map;

/**
 * 通知中心接口；查询历史与标记已读，实时通知经 WebSocket 推送。
 */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    /**
     * 返回当前用户通知列表（含 isRead，按时间倒序）。
     */
    @GetMapping
    public ApiResponse<List<NotificationResponse>> list(@AuthenticationPrincipal Long userId) {
        return ApiResponse.ok(notificationService.list(userId));
    }

    /**
     * 标记单条通知已读（幂等）。
     */
    @PostMapping("/{notificationId}/read")
    public ApiResponse<Map<String, Object>> markRead(
        @AuthenticationPrincipal Long userId,
        @PathVariable Long notificationId) {
        notificationService.markRead(userId, notificationId);
        return ApiResponse.ok(Map.of());
    }

    /**
     * 全部通知已读（幂等）。
     */
    @PostMapping("/read-all")
    public ApiResponse<Map<String, Object>> markAllRead(
        @AuthenticationPrincipal Long userId) {
        notificationService.markAllRead(userId);
        return ApiResponse.ok(Map.of());
    }
}
