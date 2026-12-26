package qg.qgent.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.attachment.dto.UploadCredential;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.dto.AvatarConfirmRequest;
import qg.qgent.user.dto.AvatarConfirmResponse;
import qg.qgent.user.dto.AvatarCredentialResponse;
import qg.qgent.user.mapper.UserMapper;

/** AvatarService 头像上传业务测试：凭证透传、真实 MySQL 写入头像 URL 并清理被替换的旧对象。 */
class AvatarServiceTest {

    @Test
    void credentialPassesThroughAndConfirmPersistsAvatarUrlInMysql() throws Exception {
        try (var db = new IsolatedMysql(UserMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,avatar_url,password_hash,status)
                      VALUES (7,'alice@example.org','Alice','https://bucket/avatars/7/old.jpg','hash','ACTIVE');
                    """);
            }
            UserMapper userMapper = db.mapper(UserMapper.class);
            AvatarStorageService storage = mock(AvatarStorageService.class);
            AvatarService service = new AvatarService(userMapper, storage);

            String objectKey = "avatars/7/abc.png";
            when(storage.createCredential(eq("avatars"), eq(7L), eq("image/png"), eq(1024L)))
                .thenReturn(
                    new AvatarStorageService.AvatarCredential(
                        objectKey,
                        new UploadCredential(
                            "https://put-url", "PUT", Map.of(), LocalDateTime.now())));

            AvatarCredentialResponse credential = service.credential(7L, "image/png", 1024L);
            assertThat(credential.objectKey()).isEqualTo(objectKey);
            assertThat(credential.uploadUrl()).isEqualTo("https://put-url");

            String newKey = "avatars/7/new.jpg";
            when(storage.confirm("avatars", 7L, newKey)).thenReturn("https://public/" + newKey);
            AvatarConfirmResponse confirmed = service.confirm(7L, new AvatarConfirmRequest(newKey));

            assertThat(confirmed.avatarUrl()).isEqualTo("https://public/" + newKey);
            assertThat(userMapper.selectById(7L).getAvatarUrl()).isEqualTo("https://public/" + newKey);
            verify(storage)
                .deleteReplacedAfterCommit(
                    "avatars", 7L, "https://bucket/avatars/7/old.jpg", newKey);
        }
    }
}
