package qg.qgent.chat.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qg.qgent.chat.dto.Mention;
import qg.qgent.chat.event.MessageSentEvent;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

import java.util.List;
import java.util.Set;

final class MessageMentionNotifications {
    private static final Logger log = LoggerFactory.getLogger(MessageService.class);

    private final UserMapper userMapper;
    private final NotificationService notificationService;
    private final MessageViews views;
    private final TopicService topics;

    MessageMentionNotifications(
        UserMapper userMapper, NotificationService notificationService, MessageViews views, TopicService topics) {
        this.userMapper = userMapper;
        this.notificationService = notificationService;
        this.views = views;
        this.topics = topics;
    }

    void notifyUsers(MessageSentEvent event, String topicName, String textPreview) {
        List<Mention> mentions = event.mentions();
        if (mentions == null || mentions.isEmpty()) {
            return;
        }
        try {
            Long excludedUserId = event.isAgentSender() ? null : event.senderId();
            List<Long> users =
                mentions.stream()
                    .filter(m -> "USER".equals(m.type()))
                    .filter(m -> m.id() != null && !m.id().equals(excludedUserId))
                    .map(Mention::id)
                    .distinct()
                    .toList();
            if (users.isEmpty()) {
                return;
            }
            String senderName =
                event.isAgentSender()
                    ? views.agentDisplayName(event.senderId())
                    : senderDisplayName(event.senderId() != null ? event.senderId() : event.actor());
            String title = "有人在Topic中提到了你";
            String description =
                senderName
                    + " 在 Topic「"
                    + topicName
                    + "」中提到了你"
                    + (textPreview == null || textPreview.isBlank()
                        ? ""
                        : "：" + textPreview);
            Set<Long> visibleUsers = topics.memberUserIds(event.topicId());
            for (Long userId : users) {
                if (!visibleUsers.contains(userId)) continue;
                notificationService.notify(
                    userId,
                    event.projectId(),
                    event.topicId(),
                    "MESSAGE_MENTION",
                    title,
                    description,
                    event.messageId() == null ? null : event.messageId().toString());
            }
        } catch (RuntimeException e) {
            log.warn(
                "mention notification skipped, projectId={}, topicId={}, actor={}: {}",
                event.projectId(),
                event.topicId(),
                event.actor(),
                e.getMessage());
        }
    }

    /**
     * 发送者显示名（用户）；查询失败回退「成员」。
     */
    private String senderDisplayName(Long actor) {
        try {
            UserEntity sender = userMapper.selectById(actor);
            return sender == null
                || sender.getDisplayName() == null
                || sender.getDisplayName().isBlank()
                ? "成员"
                : sender.getDisplayName();
        } catch (RuntimeException e) {
            return "成员";
        }
    }
}
