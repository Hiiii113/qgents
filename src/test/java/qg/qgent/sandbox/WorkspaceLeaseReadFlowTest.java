package qg.qgent.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.execution.handler.RepositoryFileResolver;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.runtime.SandboxAllocation;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.sandbox.service.SandboxSession;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.sandbox.tool.CodingTools;
import qg.qgent.skill.service.ProjectSkillLock;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkSession;

/** 验证写租约与容器持有期间，另一运行仍可读取和搜索真实工作区文件。 */
class WorkspaceLeaseReadFlowTest {
    private static final long PROJECT_ID = 7L;
    private static final long WORKSPACE_ID = 11L;
    private static final long WRITER_RUN_ID = 21L;
    private static final long READER_RUN_ID = 22L;

    @TempDir Path root;
    private WorkspaceMapper workspaceMapper;
    private SandboxService sandboxes;
    private SandboxSessionManager sessions;
    private CodingTools writer;
    private CodingTools reader;
    private Path workspaceDirectory;

    @BeforeEach
    void setUp() {
        ProjectDirectoryService directories =
            new ProjectDirectoryService(root.toString(), root.toString());
        workspaceMapper = mock(WorkspaceMapper.class);
        sandboxes = mock(SandboxService.class);
        WorkspaceEntity workspace = new WorkspaceEntity();
        workspace.setId(WORKSPACE_ID);
        workspace.setProjectId(PROJECT_ID);
        when(workspaceMapper.selectById(WORKSPACE_ID)).thenReturn(workspace);
        when(workspaceMapper.selectActiveById(WORKSPACE_ID)).thenReturn(workspace);
        var executions = mock(CommandExecutionService.class);
        sessions =
            new SandboxSessionManager(
                sandboxes,
                directories,
                executions,
                new SandboxProperties(),
                workspaceMapper);
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        RepositoryFileResolver resolver = new RepositoryFileResolver();
        SandboxFiles files =
            new SandboxFiles(
                paths,
                workspaceMapper,
                new FileReadTool(resolver),
                new FileWriteTool(resolver),
                new FileEditTool(resolver),
                new FileSearchTool(resolver),
                directories,
                new ProjectSkillLock(),
                mock(ProjectAccessService.class));
        writer = new CodingTools(1L, PROJECT_ID, session(WRITER_RUN_ID), files);
        reader = new CodingTools(1L, PROJECT_ID, session(READER_RUN_ID), files);
        workspaceDirectory = paths.resolveLocalPath(PROJECT_ID + "/workspaces/" + WORKSPACE_ID);
    }

    @Test
    void anotherRunCanReadAndSearchWhileWriteLeaseAndSandboxAreHeld() {
        SandboxAllocation sandbox = allocation();
        when(sandboxes.create(any(), any(), anyString(), anyString())).thenReturn(sandbox);

        assertThat(writer.writeFile("notes.txt", "needle\n").isOk()).isTrue();
        verify(sandboxes, never()).create(any(), any(), anyString(), anyString());
        verify(sandboxes, never()).destroy(any());
        SandboxSession writerSandbox =
            sessions.acquire(WRITER_RUN_ID, PROJECT_ID, WORKSPACE_ID);
        verify(sandboxes, times(1)).create(any(), any(), anyString(), anyString());

        assertThat(reader.readFile("notes.txt", null, null, null).text()).isEqualTo("needle\n");
        assertThat(reader.findFiles("**/*.txt", null, null).text()).isEqualTo("notes.txt");
        assertThat(reader.grepSearch("needle", null, null, null, null, null, null, null).text())
            .isEqualTo("notes.txt:1:needle");
        assertThatThrownBy(() -> reader.writeFile("blocked.txt", "x"))
            .isInstanceOfSatisfying(
                ApiException.class,
                failure -> {
                    assertThat(failure.status().value()).isEqualTo(409);
                    assertThat(failure.code()).isEqualTo("WORKSPACE_WRITE_LEASE_HELD");
                });
        assertThat(workspaceDirectory.resolve("blocked.txt")).doesNotExist();
        verify(sandboxes, times(1)).create(any(), any(), anyString(), anyString());

        sessions.release(WORKSPACE_ID, WRITER_RUN_ID);
        verify(sandboxes, never()).destroy(writerSandbox.sandboxId());
        when(sandboxes.forWorkspace(writerSandbox.storageKey())).thenReturn(java.util.List.of(sandbox));
        when(sandboxes.isRunning(sandbox)).thenReturn(true);
        assertThat(reader.writeFile("after.txt", "ok").isOk()).isTrue();
        assertThat(workspaceDirectory.resolve("after.txt")).hasContent("ok");
        assertThat(sessions.acquire(READER_RUN_ID, PROJECT_ID, WORKSPACE_ID).sandboxId())
            .isEqualTo(writerSandbox.sandboxId());
        verify(sandboxes, times(1)).create(any(), any(), anyString(), anyString());
        sessions.release(WORKSPACE_ID, READER_RUN_ID);
    }

    private WorkSession session(long runId) {
        return new WorkSession() {
            @Override
            public Long workspaceId() {
                return WORKSPACE_ID;
            }

            @Override
            public Long readableWorkspaceId() {
                return WORKSPACE_ID;
            }

            @Override
            public Long ensure() {
                return sessions.acquire(runId, PROJECT_ID, WORKSPACE_ID).workspaceId();
            }

            @Override
            public Long ensure(Long workspaceId) {
                return sessions.acquire(runId, PROJECT_ID, workspaceId).workspaceId();
            }

            @Override
            public Long ensureLease() {
                sessions.acquireLease(runId, PROJECT_ID, WORKSPACE_ID);
                return WORKSPACE_ID;
            }

            @Override
            public void select(Long workspaceId) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private SandboxAllocation allocation() {
        Instant now = Instant.now();
        return new SandboxAllocation(
            UUID.randomUUID(),
            WRITER_RUN_ID,
            PROJECT_ID + "/workspaces/" + WORKSPACE_ID,
            "dev-tools",
            "READY",
            "FAKE",
            now,
            now,
            now.plus(Duration.ofMinutes(30)),
            now.plus(Duration.ofHours(4)),
            Duration.ofMinutes(15),
            null);
    }
}
