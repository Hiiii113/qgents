package qg.qgent.realtime.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.realtime.websocket.RealtimeFrame;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 把已提交的业务事实转换成实时帧：提交后按项目或接收用户维度计算可见用户，再通过
 * {@link RealtimeHub} 推送。事件不落库，断线后由客户端重新拉取快照。
 */
@Service
public class EventService {
    private static final Logger log = LoggerFactory.getLogger(EventService.class);

    private final ProjectMemberMapper projectMemberMapper;
    private final TopicMapper topicMapper;
    private final RealtimeHub realtimeHub;

    public EventService(
        ProjectMemberMapper projectMemberMapper,
        TopicMapper topicMapper,
        RealtimeHub realtimeHub) {
        this.projectMemberMapper = projectMemberMapper;
        this.topicMapper = topicMapper;
        this.realtimeHub = realtimeHub;
    }

    /**
     * 发布项目级事件：Topic事件只发给该Topic 成员，其它事件发给全部项目成员。
     */
    public void publish(
        Long projectId,
        Long topicId,
        String eventType,
        String resourceId,
        Map<String, Object> payload) {
        afterCommit(
            () ->
                dispatch(
                    "project",
                    eventType,
                    () -> projectRecipients(projectId, topicId),
                    id(projectId),
                    id(topicId),
                    null,
                    resourceId,
                    payload));
    }

    /**
     * 发布通知级事件：只发给接收用户自己的在线连接。
     */
    public void publishNotification(
        Long recipientUserId,
        Long notificationId,
        String eventType,
        Map<String, Object> payload) {
        if (recipientUserId == null) {
            return;
        }
        afterCommit(
            () ->
                dispatch(
                    "notification",
                    eventType,
                    () -> Set.of(recipientUserId),
                    null,
                    null,
                    id(recipientUserId),
                    id(notificationId),
                    payload));
    }

    /** 项目成员关系随事务删除时，使用删除前捕获的接收者。 */
    public void publishToUsers(
        Set<Long> recipients, Long projectId, String eventType, String resourceId,
        Map<String, Object> payload) {
        afterCommit(() -> dispatch("project", eventType, () -> recipients,
            id(projectId), null, null, resourceId, payload));
    }

    /**
     * 会话事件按当前可见用户推送，项目级事件按项目成员推送。
     */
    private Set<Long> projectRecipients(Long projectId, Long topicId) {
        if (topicId != null) {
            return Set.copyOf(topicMapper.selectVisibleUserIds(topicId));
        }
        return projectMemberMapper.selectMembers(projectId).stream()
            .map(member -> member.getUserId())
            .collect(Collectors.toSet());
    }

    /**
     * 业务事务提交后才推送，避免客户端收到帧后读到尚未提交的数据；不在事务中则立即推送。
     */
    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
    }

    /**
     * 计算可见用户并推送一帧；推送失败只记日志，不影响已经提交的业务写入。
     */
    private void dispatch(
        String scope,
        String eventType,
        Supplier<Set<Long>> recipients,
        String projectId,
        String topicId,
        String recipientUserId,
        String resourceId,
        Map<String, Object> payload) {
        try {
            realtimeHub.broadcastToUsers(
                recipients.get(),
                RealtimeFrame.of(
                    eventType,
                    scope,
                    projectId,
                    topicId,
                    recipientUserId,
                    resourceId,
                    payload));
        } catch (Exception e) {
            log.warn(
                "realtime fan-out failed, scope={}, eventType={}: {}",
                scope,
                eventType,
                e.getMessage());
        }
    }

    private String id(Long value) {
        return value == null ? null : value.toString();
    }
}
