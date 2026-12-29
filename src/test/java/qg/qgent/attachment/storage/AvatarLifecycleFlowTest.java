package qg.qgent.attachment.storage;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.config.AliyunOssProperties;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.notification.mapper.NotificationMapper;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.dto.ProjectUpdateRequest;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.service.ProjectService;
import qg.qgent.project.service.ProjectDeletionService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.support.HttpFlowFixture;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.dto.AvatarConfirmRequest;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.user.service.AvatarService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AvatarLifecycleFlowTest {
    @Test
    void userAndProjectReplacementRespectCommitRollbackAndSameKeyConfirmation() throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash,avatar_url)
                      VALUES (1,'a@example.org','A','unused','https://assets.example/avatars/1/old.png');
                    INSERT INTO projects(id,created_by,name,avatar_url)
                      VALUES (1,1,'Project','https://assets.example/projects/1/old.png');
                    INSERT INTO project_members(project_id,user_id,role) VALUES (1,1,'PROJECT_ADMIN');
                    """);
            }
            var session = db.transactionalSession(UserMapper.class, ProjectMapper.class, ProjectMemberMapper.class,
                AgentMapper.class, TopicMapper.class, NotificationMapper.class);
            var users = session.getMapper(UserMapper.class);
            var projectRows = session.getMapper(ProjectMapper.class);
            var members = session.getMapper(ProjectMemberMapper.class);
            OSS oss = mock(OSS.class);
            when(oss.doesObjectExist(eq("avatars"), anyString())).thenReturn(true);
            var properties = new AliyunOssProperties();
            properties.setEnabled(true);
            properties.setEndpoint("https://oss.example");
            properties.setBucketName("avatars");
            properties.setAccessKeyId("test-id");
            properties.setAccessKeySecret("test-secret");
            properties.setPublicBaseUrl("https://assets.example");
            var beans = new StaticListableBeanFactory();
            beans.addBean("oss", oss);
            var storage = new AvatarStorageService(beans.getBeanProvider(OSS.class), properties);
            var events = new EventService(members, session.getMapper(TopicMapper.class), new RealtimeHub(web.json));
            web.bean(AvatarService.class, () -> new AvatarService(users, storage));
            web.bean(ProjectService.class, () -> new ProjectService(projectRows, members, users,
                new ProjectAccessService(projectRows, members), web::publishEvent,
                new NotificationService(session.getMapper(NotificationMapper.class), events), events, storage,
                new AgentService(session.getMapper(AgentMapper.class)),
                mock(qg.qgent.sandbox.service.SandboxSessionManager.class), mock(ProjectDeletionService.class)));
            web.start();
            var avatars = web.get(AvatarService.class);
            var projects = web.get(ProjectService.class);
            var tx = db.transactions();
            when(oss.generatePresignedUrl(eq("avatars"), anyString(), any(java.util.Date.class),
                eq(com.aliyun.oss.HttpMethod.PUT))).thenReturn(new java.net.URI("https://upload.example/avatar").toURL());
            var credential = avatars.credential(1L, "image/png", 1024L);
            assertThat(credential.objectKey()).startsWith("avatars/1/").endsWith(".png");
            assertThat(credential.uploadUrl()).isEqualTo("https://upload.example/avatar");
            var projectCredential = projects.avatarCredential(1L, 1L, "image/png", 1024L);
            assertThat(projectCredential.objectKey()).startsWith("projects/1/").endsWith(".png");
            assertThat(projectCredential.credential().uploadUrl()).isEqualTo("https://upload.example/avatar");

            tx.executeWithoutResult(status -> {
                assertThat(avatars.confirm(1L, new AvatarConfirmRequest("avatars/1/new.png")).avatarUrl())
                    .isEqualTo("https://assets.example/avatars/1/new.png");
                projects.updateAvatar(1L, 1L, "projects/1/new.png");
                verify(oss, never()).deleteObject(anyString(), anyString());
                assertThat(users.selectById(1L).getAvatarUrl()).endsWith("/new.png");
                assertThat(projectRows.selectById(1L).getAvatarUrl()).endsWith("/new.png");
                assertPersistedUrls(db, "old.png", "old.png");
            });
            assertPersistedUrls(db, "new.png", "new.png");
            verify(oss).deleteObject("avatars", "avatars/1/old.png");
            verify(oss).deleteObject("avatars", "projects/1/old.png");
            clearInvocations(oss);

            tx.executeWithoutResult(status -> {
                avatars.confirm(1L, new AvatarConfirmRequest("avatars/1/rolled-back.png"));
                projects.updateAvatar(1L, 1L, "projects/1/rolled-back.png");
                verify(oss, never()).deleteObject(anyString(), anyString());
                status.setRollbackOnly();
            });
            assertPersistedUrls(db, "new.png", "new.png");
            verify(oss, never()).deleteObject(anyString(), anyString());

            avatars.confirm(1L, new AvatarConfirmRequest("avatars/1/new.png"));
            projects.updateAvatar(1L, 1L, "projects/1/new.png");
            assertPersistedUrls(db, "new.png", "new.png");
            verify(oss, never()).deleteObject(anyString(), anyString());

            tx.executeWithoutResult(status -> {
                assertThat(projects.update(1L, 1L, new ProjectUpdateRequest(null, null, " ")).avatarUrl()).isNull();
                verify(oss, never()).deleteObject(anyString(), anyString());
                assertPersistedUrls(db, "new.png", "new.png");
                status.setRollbackOnly();
            });
            assertPersistedUrls(db, "new.png", "new.png");
            verify(oss, never()).deleteObject(anyString(), anyString());
            tx.executeWithoutResult(status -> {
                projects.update(1L, 1L, new ProjectUpdateRequest(null, null, ""));
                verify(oss, never()).deleteObject(anyString(), anyString());
            });
            assertThat(projectRows.selectById(1L).getAvatarUrl()).isNull();
            verify(oss).deleteObject("avatars", "projects/1/new.png");

            doThrow(new OSSException("delete unavailable")).when(oss).deleteObject("avatars", "avatars/1/new.png");
            avatars.confirm(1L, new AvatarConfirmRequest("avatars/1/final.png"));
            verify(oss).deleteObject("avatars", "avatars/1/new.png");
            assertThat(users.selectById(1L).getAvatarUrl()).isEqualTo("https://assets.example/avatars/1/final.png");
            projects.updateAvatar(1L, 1L, "projects/1/final.png");
            doThrow(new OSSException("delete unavailable")).when(oss).deleteObject("avatars", "projects/1/final.png");
            projects.updateAvatar(1L, 1L, "projects/1/replacement.png");
            verify(oss).deleteObject("avatars", "projects/1/final.png");
            assertPersistedUrls(db, "final.png", "replacement.png");
        }
    }

    private static void assertPersistedUrls(IsolatedMysql db, String userFile, String projectFile) {
        try (var connection = db.openConnection(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT u.avatar_url, p.avatar_url FROM users u JOIN projects p ON p.created_by=u.id WHERE p.id=1")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo("https://assets.example/avatars/1/" + userFile);
            assertThat(result.getString(2)).isEqualTo("https://assets.example/projects/1/" + projectFile);
        } catch (java.sql.SQLException exception) {
            throw new AssertionError(exception);
        }
    }
}
