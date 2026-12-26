package qg.qgent.notification.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import qg.qgent.notification.entity.NotificationEntity;
import qg.qgent.support.IsolatedMysql;

class NotificationMapperTest {

    @Test
    void listsNewestFirstAndMarksOnlyOwnersNotificationsRead() throws Exception {
        try (var db = new IsolatedMysql(NotificationMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'a@example.org','A','unused'),(2,'b@example.org','B','unused');
                    """);
            }
            NotificationMapper mapper = db.mapper(NotificationMapper.class);
            LocalDateTime base = LocalDateTime.of(2026, 4, 1, 10, 0, 0);
            NotificationEntity first = insert(mapper, 1L, "旧通知", base);
            NotificationEntity second = insert(mapper, 1L, "新通知", base.plusMinutes(5));
            NotificationEntity otherUser = insert(mapper, 2L, "他人通知", base.plusMinutes(10));

            assertThat(mapper.listByRecipient(1L))
                .extracting(NotificationEntity::getId)
                .containsExactly(second.getId(), first.getId());

            LocalDateTime readAt = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
            // 不能标记他人通知已读。
            assertThat(mapper.markRead(otherUser.getId(), 1L, readAt)).isZero();
            assertThat(mapper.selectById(otherUser.getId()).getIsRead()).isFalse();

            // 标记自己的单条通知已读。
            assertThat(mapper.markRead(first.getId(), 1L, readAt)).isEqualTo(1);
            assertThat(mapper.selectById(first.getId()).getIsRead()).isTrue();
            assertThat(mapper.selectById(first.getId()).getReadAt()).isEqualTo(readAt);

            // 一键已读只更新该用户剩余未读，不影响他人。
            assertThat(mapper.markAllRead(1L, readAt)).isEqualTo(1);
            assertThat(mapper.markAllRead(1L, readAt)).isZero();
            assertThat(mapper.selectById(second.getId()).getIsRead()).isTrue();
            assertThat(mapper.selectById(otherUser.getId()).getIsRead()).isFalse();
        }
    }

    private static NotificationEntity insert(
        NotificationMapper mapper, Long recipientUserId, String title, LocalDateTime createdAt) {
        NotificationEntity entity = new NotificationEntity();
        entity.setRecipientUserId(recipientUserId);
        entity.setKind("PROJECT_ADDED");
        entity.setTitle(title);
        entity.setIsRead(false);
        entity.setCreatedAt(createdAt);
        mapper.insert(entity);
        return entity;
    }
}
