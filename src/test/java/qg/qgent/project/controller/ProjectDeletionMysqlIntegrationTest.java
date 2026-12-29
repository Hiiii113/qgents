package qg.qgent.project.controller;

import com.aliyun.oss.OSS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import qg.qgent.agent.mapper.AgentMapper;
import qg.qgent.agent.service.AgentService;
import qg.qgent.attachment.config.AliyunOssProperties;
import qg.qgent.attachment.mapper.AttachmentMapper;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.attachment.storage.LocalAttachmentStorage;
import qg.qgent.chat.mapper.DirectConversationMapper;
import qg.qgent.chat.mapper.TopicMapper;
import qg.qgent.chat.service.MessageService;
import qg.qgent.chat.service.TopicService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.github.service.GitHubItemCache;
import qg.qgent.harness.mapper.AgentPlanMapper;
import qg.qgent.harness.mapper.AgentRunMapper;
import qg.qgent.harness.mapper.AgentRunToolMapper;
import qg.qgent.harness.runtime.AgentStreamService;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.mcp.mapper.McpMapper;
import qg.qgent.mcp.service.McpCatalogCache;
import qg.qgent.memory.service.MemoryDocument;
import qg.qgent.memory.service.TopicMemoryMetaStore;
import qg.qgent.memory.service.TopicMemoryService;
import qg.qgent.notification.service.NotificationService;
import qg.qgent.project.mapper.ProjectDeletionMapper;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.service.ProjectDeletionService;
import qg.qgent.project.service.ProjectService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.realtime.service.RealtimeHub;
import qg.qgent.realtime.websocket.RealtimeFrame;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.HttpFlowFixture;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;
import qg.qgent.workspace.mapper.WorkspaceMapper;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProjectDeletionMysqlIntegrationTest {
    private static final long PROJECT = 10L;
    private static final long SIBLING = 20L;
    private static final long ADMIN = 1L;
    private static final long MEMBER = 2L;
    private static final long OUTSIDER = 3L;

    @TempDir Path root;

    @Test
    void rejectsMissingOrInaccessibleProjectsActiveProjectsActiveRunsAndWriteLeases() throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            seedUsers(db);
            seedProject(db, PROJECT, "ACTIVE");
            var fixture = new Fixture(db, web, root);

            fixture.deleteProject(ADMIN, SIBLING).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("PROJECT_NOT_FOUND"));
            fixture.deleteProject(OUTSIDER, PROJECT).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("PROJECT_NOT_FOUND"));
            fixture.deleteProject(ADMIN, PROJECT).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PROJECT_NOT_ARCHIVED"));

            fixture.sessions.acquireLease(123L, PROJECT, PROJECT);
            execute(db, "UPDATE projects SET status = 'ARCHIVED' WHERE id = 10");
            fixture.deleteProject(MEMBER, PROJECT).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("PROJECT_ADMIN_REQUIRED"));
            fixture.deleteProject(ADMIN, PROJECT).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("WORKSPACE_WRITE_LEASE_HELD"));
            fixture.sessions.release(PROJECT, 123L);

            for (String runStatus : List.of("RUNNING", "CANCELLING")) {
                execute(db, "UPDATE agent_runs SET status = '" + runStatus + "' WHERE project_id = 10");
                var before = snapshot(db);
                fixture.deleteProject(ADMIN, PROJECT).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("PROJECT_HAS_ACTIVE_RUNS"));
                assertThat(snapshot(db)).isEqualTo(before);
            }
            assertThatThrownBy(() -> web.get(AgentRunService.class)
                .startRoot(PROJECT, PROJECT, PROJECT, PROJECT, ADMIN, "queued", null))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("PROJECT_NOT_FOUND"));
            verifyNoInteractions(fixture.hub, fixture.oss);
        }
    }

    @Test
    void rollbackRestoresStagedFilesAndAllRowsBeforeReleasingTheProjectLock() throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            seedUsers(db);
            seedProject(db, PROJECT, "ARCHIVED");
            var fixture = new Fixture(db, web, root);
            Path memory = fixture.writeProjectFiles(PROJECT);
            var before = snapshot(db);

            db.transactions().executeWithoutResult(status -> {
                web.get(ProjectService.class).delete(ADMIN, PROJECT);

                assertThat(memory).doesNotExist();
                assertThat(fixture.attachmentPath(PROJECT)).exists();
                verifyNoInteractions(fixture.hub, fixture.oss);
                assertThatThrownBy(() -> CompletableFuture.runAsync(
                    () -> fixture.sessions.acquireLease(123L, PROJECT, PROJECT)).get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ApiException.class)
                    .cause().isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("WORKSPACE_WRITE_LEASE_HELD"));
                status.setRollbackOnly();
            });

            assertThat(snapshot(db)).isEqualTo(before);
            assertThat(memory).hasContent("project memory");
            assertThat(fixture.attachmentPath(PROJECT)).hasContent("attachment");
            try (var entries = Files.list(memory.getParent().getParent())) {
                assertThat(entries.toList()).containsExactly(memory.getParent());
            }
            verifyNoInteractions(fixture.hub, fixture.oss);
        }
    }

    @Test
    void deletesEveryProjectRowAndFileAndPublishesToFormerMembersOnly() throws Exception {
        try (var db = new IsolatedMysql(); var web = new HttpFlowFixture(db)) {
            seedUsers(db);
            seedProject(db, SIBLING, "ACTIVE");
            execute(db, "UPDATE agent_runs SET status = 'RUNNING' WHERE project_id = 20");
            var siblingRows = snapshot(db);
            seedProject(db, PROJECT, "ARCHIVED");
            var fixture = new Fixture(db, web, root);
            Path memory = fixture.writeProjectFiles(PROJECT);
            Path siblingMemory = fixture.writeProjectFiles(SIBLING);
            var warm = mock(SandboxAllocation.class);
            UUID sandboxId = UUID.randomUUID();
            when(warm.getId()).thenReturn(sandboxId);
            when(fixture.sandboxes.forWorkspace("10/workspaces/10")).thenReturn(List.of(warm));

            fixture.deleteProject(ADMIN, PROJECT).andExpect(status().isNoContent()).andExpect(content().string(""));

            assertThat(snapshot(db)).isEqualTo(siblingRows);
            assertThat(memory.getParent()).doesNotExist();
            assertThat(fixture.attachmentPath(PROJECT).getParent().getParent()).doesNotExist();
            assertThat(siblingMemory).hasContent("project memory");
            assertThat(fixture.attachmentPath(SIBLING)).hasContent("attachment");
            try (var entries = Files.list(memory.getParent().getParent())) {
                assertThat(entries.toList()).containsExactly(siblingMemory.getParent());
            }
            verify(fixture.executions).destroySandbox(sandboxId);
            verify(fixture.oss).deleteObject("avatars", "projects/10/avatar.png");
            verifyNoMoreInteractions(fixture.oss);
            verify(fixture.hub).broadcastToUsers(eq(Set.of(ADMIN, MEMBER)), assertArg((RealtimeFrame frame) -> {
                assertThat(frame.type()).isEqualTo("project.deleted");
                assertThat(frame.scope()).isEqualTo("project");
                assertThat(frame.projectId()).isEqualTo("10");
                assertThat(frame.resourceId()).isEqualTo("10");
                assertThat(frame.payload()).containsAllEntriesOf(Map.of(
                    "projectId", "10", "resourceType", "PROJECT", "resourceId", "10", "eventVersion", 1));
                assertThat(Instant.parse((String) frame.payload().get("updatedAt"))).isBeforeOrEqualTo(frame.sentAt());
            }));
            verifyNoMoreInteractions(fixture.hub);
            fixture.deleteProject(ADMIN, PROJECT).andExpect(status().isNotFound());

            var memories = web.get(TopicMemoryService.class);
            assertThat(memories.readWithRevision(PROJECT, PROJECT).content()).isEmpty();
            assertThatThrownBy(() -> memories.writeIfRevisionMatches(PROJECT, PROJECT, 0, "late memory", 1))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("PROJECT_NOT_FOUND"));
            assertThatThrownBy(() -> memories.markDiscovered(PROJECT, PROJECT, "late discovery", Instant.now()))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("PROJECT_NOT_FOUND"));
            assertThat(memory.getParent()).doesNotExist();
        }
    }

    private static void seedUsers(IsolatedMysql db) throws Exception {
        execute(db, """
            INSERT INTO users(id,email,display_name,password_hash) VALUES
              (1,'admin@example.test','Admin','unused'),(2,'member@example.test','Member','unused'),
              (3,'outsider@example.test','Outsider','unused');
            INSERT INTO github_installations(id,user_id,provider_installation_id,account_login,account_type)
              VALUES (1,1,100,'personal','User');
            INSERT INTO github_installation_states(actor_id,state_hash,expires_at)
              VALUES (1,REPEAT('s',32),'2027-01-01');
            INSERT INTO notifications(recipient_user_id,kind,title) VALUES (1,'SYSTEM','System notice');
            """);
    }

    private static void seedProject(IsolatedMysql db, long id, String status) throws Exception {
        execute(db, """
            SET @p = %d;
            INSERT INTO projects(id,created_by,name,status,avatar_url)
              VALUES (@p,1,'Project','%s',CONCAT('https://assets.example/projects/',@p,'/avatar.png'));
            INSERT INTO project_members(project_id,user_id,role)
              VALUES (@p,1,'PROJECT_ADMIN'),(@p,2,'PROJECT_MEMBER');
            INSERT INTO agents(id,project_id,name) VALUES (@p,@p,'Agent');
            INSERT INTO topics(id,project_id,created_by,kind,name)
              VALUES (@p,@p,1,'TOPIC','Topic'),(@p+1,@p,1,'DIRECT','Direct');
            INSERT INTO topic_users(topic_id,user_id) VALUES (@p,2);
            INSERT INTO topic_agents(topic_id,agent_id) VALUES (@p,@p);
            INSERT INTO direct_conversations(topic_id,project_id,participant_a_type,participant_a_id,
              participant_b_type,participant_b_id) VALUES (@p+1,@p,'USER',1,'AGENT',@p);
            INSERT INTO messages(id,topic_id,sequence_no,sender_type,author_user_id,content)
              VALUES (@p,@p,1,'USER',1,JSON_OBJECT('text','original')),
                     (@p+2,@p+1,1,'USER',1,JSON_OBJECT('text','direct message'));
            INSERT INTO messages(id,topic_id,sequence_no,sender_type,sender_agent_id,content,reply_to_message_id)
              VALUES (@p+1,@p,2,'AGENT',@p,JSON_OBJECT('text','reply'),@p);
            INSERT INTO attachments(id,project_id,uploaded_by,object_key,file_name,status)
              VALUES (@p,@p,1,CONCAT('projects/',@p,'/attachments/',@p),'file.txt','READY'),
                     (@p+1,@p,2,NULL,'pending.txt','PENDING');
            INSERT INTO skills(id,project_id,created_by,directory_name,name,description)
              VALUES (@p,@p,1,'skill','Skill','test skill');
            INSERT INTO workspaces(id,project_id,topic_id) VALUES (@p,@p,@p),(@p+1,@p,NULL);
            INSERT INTO agent_runs(id,project_id,topic_id,agent_id,trigger_message_id,workspace_id,created_by,status,instruction)
              VALUES (@p,@p,@p,@p,@p,@p,1,'SUCCEEDED','task');
            INSERT INTO agent_run_tools(id,run_id,tool_call_id,tool,round,state)
              VALUES (@p,@p,'call','read_file',1,'ok');
            INSERT INTO agent_plans(id,project_id,topic_id,agent_id,steps_json)
              VALUES (@p,@p,@p,@p,JSON_ARRAY());
            INSERT INTO notifications(id,recipient_user_id,project_id,topic_id,kind,title)
              VALUES (@p,2,@p,NULL,'PROJECT_ADDED','Project added'),
                     (@p+1,2,NULL,@p,'MESSAGE_MENTION','Topic mention');
            INSERT INTO topic_read_state(user_id,topic_id,last_read_sequence_no) VALUES (2,@p,2);
            INSERT INTO user_topic_preference(user_id,topic_id,pinned) VALUES (2,@p,1);
            INSERT INTO mcp_servers(id,project_id,name,endpoint,auth_mode)
              VALUES (@p,@p,'MCP','https://example.test/mcp','BEARER');
            INSERT INTO mcp_credentials(id,server_id,access_token) VALUES (@p,@p,'unused');
            INSERT INTO mcp_agent_assignments(credential_id,agent_id) VALUES (@p,@p);
            INSERT INTO project_repositories(id,project_id,installation_id,provider_repository_id,full_name,
              default_branch,html_url,private_repository)
              VALUES (@p,@p,1,1,'personal/repo','main','https://example.test/repo',0);
            """.formatted(id, status));
    }

    private static void execute(IsolatedMysql db, String sql) throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Map<String, Set<List<String>>> snapshot(IsolatedMysql db) throws Exception {
        var tables = new ArrayList<String>();
        var snapshot = new HashMap<String, Set<List<String>>>();
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            try (var result = statement.executeQuery("SHOW TABLES")) {
                while (result.next()) tables.add(result.getString(1));
            }
            for (String table : tables) {
                var rows = new HashSet<List<String>>();
                try (var result = statement.executeQuery("SELECT * FROM " + table)) {
                    int columns = result.getMetaData().getColumnCount();
                    while (result.next()) {
                        var row = new ArrayList<String>(columns);
                        for (int column = 1; column <= columns; column++) row.add(result.getString(column));
                        rows.add(row);
                    }
                }
                snapshot.put(table, rows);
            }
        }
        return snapshot;
    }

    private static final class Fixture {
        private final RealtimeHub hub = mock(RealtimeHub.class);
        private final OSS oss = mock(OSS.class);
        private final SandboxService sandboxes = mock(SandboxService.class);
        private final CommandExecutionService executions = mock(CommandExecutionService.class);
        private final SandboxSessionManager sessions;
        private final ProjectDirectoryService directories;
        private final LocalAttachmentStorage attachments;
        private final HttpFlowFixture web;
        private final MockMvc mvc;
        private final Path attachmentRoot;

        Fixture(IsolatedMysql db, HttpFlowFixture web, Path root) {
            this.web = web;
            var session = db.transactionalSession(ProjectDeletionMapper.class, ProjectMapper.class,
                ProjectMemberMapper.class, AgentRunMapper.class, AgentPlanMapper.class, AttachmentMapper.class,
                SkillMapper.class, WorkspaceMapper.class, DirectConversationMapper.class, TopicMapper.class,
                AgentMapper.class, McpMapper.class, ProjectRepositoryMapper.class, UserMapper.class);
            var projectRows = session.getMapper(ProjectMapper.class);
            var memberRows = session.getMapper(ProjectMemberMapper.class);
            var workspaceRows = session.getMapper(WorkspaceMapper.class);
            var topicRows = session.getMapper(TopicMapper.class);
            var agentRows = session.getMapper(AgentMapper.class);
            var runRows = session.getMapper(AgentRunMapper.class);
            var access = new ProjectAccessService(projectRows, memberRows);
            var events = new EventService(memberRows, topicRows, hub);
            var properties = new AliyunOssProperties();
            properties.setEnabled(true);
            properties.setBucketName("avatars");
            properties.setPublicBaseUrl("https://assets.example");
            var beans = new StaticListableBeanFactory(Map.of("oss", oss));
            var avatars = new AvatarStorageService(beans.getBeanProvider(OSS.class), properties);
            Path projectRoot = root.resolve("projects");
            attachmentRoot = root.resolve("attachments");
            directories = new ProjectDirectoryService(projectRoot.toString(), projectRoot.toString());
            attachments = new LocalAttachmentStorage(attachmentRoot.toString(), 900);
            sessions = new SandboxSessionManager(sandboxes, directories, executions, new SandboxProperties(), workspaceRows);
            var deletion = new ProjectDeletionService(session.getMapper(ProjectDeletionMapper.class), projectRows,
                memberRows, runRows, session.getMapper(AgentPlanMapper.class), session.getMapper(AttachmentMapper.class),
                session.getMapper(SkillMapper.class), workspaceRows, session.getMapper(DirectConversationMapper.class),
                topicRows, agentRows, session.getMapper(McpMapper.class), session.getMapper(ProjectRepositoryMapper.class),
                directories, avatars, attachments, new GitHubItemCache(), new McpCatalogCache(Duration.ofMinutes(3), 256), events);
            web.bean(ProjectService.class, () -> new ProjectService(projectRows, memberRows, session.getMapper(UserMapper.class),
                access, web::publishEvent, mock(NotificationService.class), events, avatars, new AgentService(agentRows),
                sessions, deletion));
            web.bean(ProjectController.class, () -> new ProjectController(web.get(ProjectService.class)));
            web.bean(AgentRunService.class, () -> new AgentRunService(runRows, mock(AgentRunToolMapper.class),
                mock(MessageService.class), mock(TopicService.class), access, mock(AgentStreamService.class)));
            web.bean(TopicMemoryService.class, () -> new TopicMemoryService(access, mock(TopicService.class),
                directories, new MemoryDocument(12000), new TopicMemoryMetaStore()));
            mvc = web.start();
        }

        ResultActions deleteProject(long actor, long projectId) throws Exception {
            return mvc.perform(delete("/api/v1/projects/{projectId}", projectId)
                .header("Authorization", "Bearer " + web.tokens.access(actor)));
        }

        Path writeProjectFiles(long projectId) throws Exception {
            Path memory = Files.writeString(directories.projectRoot(projectId).resolve("memory.md"), "project memory");
            Files.writeString(directories.workspace(projectId, Long.toString(projectId)).resolve("work.txt"), "workspace");
            byte[] payload = "attachment".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try (var upload = attachments.stageBytes(attachmentKey(projectId),
                new ByteArrayInputStream(payload), payload.length, 1024)) {
                upload.promote();
            }
            return memory;
        }

        Path attachmentPath(long projectId) {
            return attachmentRoot.resolve(attachmentKey(projectId));
        }

        private String attachmentKey(long projectId) {
            return "projects/" + projectId + "/attachments/" + projectId;
        }
    }
}
