package qg.qgent.workspace.tool;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.*;

class WorkspaceToolsTest {
    private final WorkspaceService workspaces = mock(WorkspaceService.class);
    private final WorkspaceRepositoryService repositories = mock(WorkspaceRepositoryService.class);
    private final WorkSession session = mock(WorkSession.class);
    private final Long topicId = 9L;
    private final WorkspaceTools tools =
            new WorkspaceTools(1L, 7L, topicId, workspaces, repositories, null, session);

    @BeforeEach
    void setUp() {
        var selected = new java.util.concurrent.atomic.AtomicReference<>(11L);
        when(session.workspaceId()).thenAnswer(ignored -> selected.get());
        doAnswer(call -> {
            selected.set(call.getArgument(0));
            return null;
        }).when(session).select(anyLong());
        when(session.ensure()).thenReturn(11L);
    }

    @Test
    void listIncludesConversationSelectedStateAndRepositoriesWithoutStartingSandbox() {
        var first = workspace(11L, topicId);
        var second = workspace(12L, null);
        var repository =
                new WorkspaceRepositoryService.RepositoryView(
                        "42",
                        "owner/repo",
                        "42",
                        "qgents/ws-11-repo-42",
                        "abcdef1234567890abcdef1234567890abcdef12",
                        "READY",
                        true,
                        true);
        when(workspaces.list(7L)).thenReturn(List.of(first, second));
        when(repositories.list(7L, first)).thenReturn(List.of(repository));
        when(repositories.list(7L, second)).thenReturn(List.of());

        ToolOutput result = tools.listWorkspaces();
        assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(result.text())
                .contains(
                        "Current workspace: 11",
                        "Workspace 11 (conversation, selected)",
                        "repo=owner/repo, path=42, branch=qgents/ws-11-repo-42, head=abcdef1, repoId=42, state=READY",
                        "Workspace 12",
                        "repositories: none")
                .doesNotContain("\"ok\"", "abcdef1234567890", "Workspace 12 (selected)");
        verify(session, never()).ensure();
        verify(session, never()).ensure(anyLong());

        when(session.workspaceId()).thenReturn(null);
        ToolOutput unselected = tools.listWorkspaces();
        assertThat(unselected.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(unselected.text())
                .contains(
                        "Current workspace: none (will be created for this conversation on demand)",
                        "Workspace 11 (conversation)")
                .doesNotContain("Workspace 11 (conversation, selected)");
    }

    @Test
    void validatesWholeBatchBeforeCreatingResources() {
        assertThatThrownBy(() -> tools.prepareWorkspace(null, true, " ", specs(repository("42"))))
                .hasMessageContaining("instruction");
        assertThatThrownBy(() -> tools.prepareWorkspace(null, true, "isolate", List.of()))
                .hasMessageContaining("repository");
        assertThatThrownBy(() -> tools.prepareWorkspace("11", true, "isolate", specs(repository("42"))))
                .hasMessageContaining("workspaceId");
        assertThatThrownBy(
                        () ->
                                tools.prepareWorkspace(
                                        null, true, "task", specs((WorkspaceTools.RepositorySpec) null)))
                .hasMessageContaining("Repository");
        assertThatThrownBy(() -> tools.prepareWorkspace(null, false, null, specs(repository("abc"))))
                .hasMessageContaining("Invalid resource ID");
        verifyNoInteractions(workspaces, repositories);
        verify(session, never()).ensure(anyLong());
    }

    @Test
    void prepareWorkspaceSchemaUsesConciseEnglishAndRejectsNumericFields() throws Exception {
        var json = new ObjectMapper();
        var registry = new ToolRegistry(json);
        registry.register(tools);
        var callback =
                registry.callbacks().stream()
                        .filter(item -> item.name().equals("prepare_workspace"))
                        .findFirst()
                        .orElseThrow();
        assertThat(callback.description())
                .contains("remote default branch")
                .doesNotContain("default workspace");
        var nested = callback.inputSchema().at("/properties/repositories/items");
        assertThat(nested.at("/type").asText()).isEqualTo("object");
        assertThat(nested.at("/properties")).hasSize(3);
        assertThat(nested.at("/required"))
                .extracting(node -> node.asText())
                .containsExactly("providerRepositoryId");
        assertThat(nested.at("/additionalProperties").asBoolean()).isFalse();
        assertThat(nested.at("/properties/providerRepositoryId/description").asText())
                .contains("decimal string");
        assertThat(nested.at("/properties/base/description").asText())
                .contains("Base", "remote default branch")
                .doesNotContain("default workspace HEAD");
        assertThat(nested.at("/properties/branch/description").asText()).contains("branch");
        assertThatThrownBy(
                        () -> callback.execute("{\"repositories\":[{\"providerRepositoryId\":43}]}"))
                .hasMessageContaining("providerRepositoryId must be a decimal string");
        assertThatThrownBy(
                        () ->
                                callback.execute(
                                        "{\"repositories\":[{\"providerRepositoryId\":\"42\",\"base\":7}]}"))
                .hasMessageContaining("base must be a string");
    }

    @Test
    void runCommandDescriptionDirectsWorkspaceSearchesToDedicatedTools() {
        assertThat(registered("run_command").description())
                .contains("find_files", "grep_search", "in parallel", "builds", "tests", "Git")
                .doesNotContain("Use rg/find to search files and code.");
    }

    @Test
    void prepareWorkspaceBindsNestedRepositoryArgumentsThroughTheRegistry() {
        var current = workspace(11L, topicId);
        when(workspaces.require(7L, 11L)).thenReturn(current);
        when(repositories.prepare(1L, 7L, current, 42L, "main", "task"))
                .thenReturn(prepared("42", "READY", null));
        var json = new ObjectMapper();
        var registry = new ToolRegistry(json);
        registry.register(tools);
        var callback =
                registry.callbacks().stream()
                        .filter(item -> item.name().equals("prepare_workspace"))
                        .findFirst()
                        .orElseThrow();

        ToolOutput result =
                callback.execute(
                        "{\"workspaceId\":\"11\",\"repositories\":[{\"providerRepositoryId\":\"42\",\"base\":\"main\",\"branch\":\"task\"}]}");
        assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(result.text())
                .contains("Prepared existing workspace 11", "repo 42: state=READY, repo=owner/repo, path=42")
                .doesNotContain("\"ok\"");
        verify(repositories).prepare(1L, 7L, current, 42L, "main", "task");
    }

    @Test
    void createsIsolatedWorkspaceAndReportsPartialFailure() {
        var created = workspace(21L, null);
        when(workspaces.create(7L)).thenReturn(created);
        when(repositories.prepare(1L, 7L, created, 42L, null, null))
                .thenReturn(prepared("42", "READY", null));
        when(repositories.prepare(1L, 7L, created, 43L, "release", null))
                .thenReturn(prepared("43", "FAILED", "指定的基线不存在"));

        when(repositories.prepare(1L, 7L, created, 44L, null, null))
                .thenReturn(prepared("44", "READY", null));
        ToolOutput result = registered("prepare_workspace").execute("""
                {"create":true,"instruction":"isolate","repositories":[
                  {"providerRepositoryId":"42"},{"providerRepositoryId":"43","base":"release"},
                  {"providerRepositoryId":"44"}]}
                """);

        assertThat(result.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("WORKSPACE_REPOSITORY_NOT_READY");
        assertThat(result.text())
                .contains(
                        "WORKSPACE_REPOSITORY_NOT_READY",
                        "Created and switched to workspace 21",
                        "repo 42",
                        "state=READY",
                        "baseCommit=base",
                        "head=abc",
                        "branch=branch",
                        "repo 43",
                        "state=FAILED",
                        "error=指定的基线不存在");
        assertThat(result.text()).contains("repo 44: state=READY");
        assertSelected(created, "Current workspace: 21", "Workspace 21 (selected)");
    }

    @Test
    void preparesCurrentSpecifiedOrDefaultWorkspaceWithoutCreatingOrSelecting() {
        var current = workspace(11L, topicId);
        when(workspaces.require(7L, 11L)).thenReturn(current);
        when(workspaces.ensureForTopic(7L, topicId)).thenReturn(current);
        when(repositories.prepare(1L, 7L, current, 42L, "main", "task"))
                .thenReturn(
                        new WorkspaceRepositoryService.Preparation(
                                "42",
                                "owner/repo",
                                "42",
                                "base",
                                "head",
                                "original",
                                "READY",
                                null,
                                "复用已有工作树"));

        for (String selected : new String[] {null, "11"}) {
            ToolOutput result =
                    tools.prepareWorkspace(selected, false, null, specs(repository("42", "main", "task")));
            assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
            assertThat(result.text())
                    .contains(
                            "Prepared existing workspace 11",
                            "path=42",
                            "baseCommit=base",
                            "head=head",
                            "branch=original",
                            "state=READY",
                            "note=复用已有工作树")
                    .doesNotContain("Created and switched");
        }
        when(session.workspaceId()).thenReturn(null);
        ToolOutput defaultResult =
                tools.prepareWorkspace(null, null, null, specs(repository("42", "main", "task")));
        assertThat(defaultResult.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(defaultResult.text())
                .contains("Prepared existing workspace 11 (selection unchanged)");
        verify(workspaces, never()).create(anyLong());
        verify(session, never()).select(anyLong());
    }

    @Test
    void sandboxFailureReportsNotStartedRepositoriesAndDoesNotSelect() {
        var created = workspace(21L, null);
        when(workspaces.create(7L)).thenReturn(created);
        when(session.ensure(21L)).thenThrow(new IllegalStateException("无法启动沙箱"));

        ToolOutput result = registered("prepare_workspace").execute("""
                {"create":true,"instruction":"isolate","repositories":[
                  {"providerRepositoryId":"42"},{"providerRepositoryId":"43"}]}
                """);

        assertThat(result.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("WORKSPACE_ENVIRONMENT_FAILED");
        assertThat(result.text())
                .contains(
                        "WORKSPACE_ENVIRONMENT_FAILED",
                        "Workspace operation failed",
                        "Workspace 21 (created, not selected)",
                        "repo 42",
                        "repo 42: state=NOT_STARTED", "repo 43: state=NOT_STARTED")
                .doesNotContain("无法启动沙箱");
        assertSelected(created, "Current workspace: 11", "Workspace 21\n");
    }

    @Test
    void unexpectedErrorKeepsCompletedItemsAndStopsRemainingWork() {
        var created = workspace(21L, null);
        when(workspaces.create(7L)).thenReturn(created);
        when(repositories.prepare(1L, 7L, created, 42L, null, null))
                .thenReturn(prepared("42", "READY", null));
        when(repositories.prepare(1L, 7L, created, 43L, null, null))
                .thenThrow(new IllegalStateException("无法保存仓库准备记录"));

        ToolOutput result = registered("prepare_workspace").execute("""
                {"create":true,"instruction":"isolate","repositories":[
                  {"providerRepositoryId":"42"},{"providerRepositoryId":"43"},{"providerRepositoryId":"44"}]}
                """);

        assertThat(result.status()).isEqualTo(ToolOutput.Status.FAILED);
        assertThat(result.errorCode()).isEqualTo("WORKSPACE_REPOSITORY_PREPARATION_FAILED");
        assertThat(result.text())
                .contains(
                        "WORKSPACE_REPOSITORY_PREPARATION_FAILED",
                        "Created and switched to workspace 21",
                        "repo 42: state=READY",
                        "repo 43: state=FAILED",
                        "repo 44: state=NOT_STARTED");
        assertSelected(created, "Current workspace: 21", "Workspace 21 (selected)");
    }

    @Test
    void useWorkspaceSelectsAndReturnsPreparedRepositoriesWithoutStartingSandbox() {
        var target = workspace(12L, null);
        when(workspaces.require(7L, 12L)).thenReturn(target);
        when(repositories.list(7L, target))
                .thenReturn(
                        List.of(
                                new WorkspaceRepositoryService.RepositoryView(
                                        "42",
                                        "owner/backend",
                                        "42",
                                        "qgents/ws-12-repo-42",
                                        "1234567890abcdef1234567890abcdef12345678",
                                        "READY",
                                        true,
                                        true),
                                new WorkspaceRepositoryService.RepositoryView(
                                        "43",
                                        "owner/frontend",
                                        "43",
                                        "feat/ui",
                                        "fedcba9876543210fedcba9876543210fedcba98",
                                        "READY",
                                        true,
                                        true)));

        ToolOutput result = tools.useWorkspace("12");

        assertThat(result.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(result.text())
                .contains(
                        "Selected workspace 12.",
                        "Prepared repositories:",
                        "repo=owner/backend, path=42, branch=qgents/ws-12-repo-42, head=1234567",
                        "repo=owner/frontend, path=43, branch=feat/ui, head=fedcba9")
                .doesNotContain("\"ok\"", "1234567890abcdef");
        verify(session).select(12L);
        verify(session, never()).ensure();
        verify(session, never()).ensure(anyLong());

        var emptyTarget = workspace(13L, topicId);
        when(workspaces.require(7L, 13L)).thenReturn(emptyTarget);
        when(repositories.list(7L, emptyTarget)).thenReturn(List.of());
        ToolOutput emptyResult = tools.useWorkspace("13");
        assertThat(emptyResult.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(emptyResult.text())
                .contains("Selected workspace 13 (conversation).", "Prepared repositories: none");
    }

    @Test
    void chineseWorkspaceServiceExceptionsNeverLeakRawChineseToModel() {
        when(workspaces.require(7L, 99L)).thenThrow(new IllegalArgumentException("工作区不存在"));
        assertThatThrownBy(() -> tools.useWorkspace("99"))
                .isInstanceOf(qg.qgent.common.web.ApiException.class)
                .satisfies(err -> {
                    var api = (qg.qgent.common.web.ApiException) err;
                    assertThat(api.code()).isEqualTo("WORKSPACE_NOT_FOUND");
                    assertThat(api.getMessage()).isEqualTo("Workspace does not exist");
                });

        var current = workspace(11L, topicId);
        when(workspaces.require(7L, 11L)).thenReturn(current);
        when(session.ensure(11L)).thenThrow(new IllegalStateException("沙箱初始化失败"));
        ToolOutput failed = tools.prepareWorkspace("11", false, null, specs(repository("42")));
        assertThat(failed.isFailed()).isTrue();
        assertThat(failed.errorCode()).isEqualTo("WORKSPACE_ENVIRONMENT_FAILED");
        assertThat(failed.text())
                .contains("Workspace operation failed")
                .doesNotContain("沙箱");
    }

    private static List<WorkspaceTools.RepositorySpec> specs(
            WorkspaceTools.RepositorySpec... specifications) {
        return java.util.Arrays.asList(specifications);
    }

    private qg.qgent.harness.tool.ToolCallback registered(String name) {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        return registry.callbacks().stream().filter(callback -> callback.name().equals(name)).findFirst().orElseThrow();
    }

    private void assertSelected(WorkspaceEntity workspace, String... expected) {
        when(workspaces.list(7L)).thenReturn(List.of(workspace));
        when(repositories.list(7L, workspace)).thenReturn(List.of());
        assertThat(registered("list_workspaces").execute("{}").text()).contains(expected);
    }

    private static WorkspaceTools.RepositorySpec repository(String id) {
        return new WorkspaceTools.RepositorySpec(id, null, null);
    }

    private static WorkspaceTools.RepositorySpec repository(String id, String base, String branch) {
        return new WorkspaceTools.RepositorySpec(id, base, branch);
    }

    private WorkspaceRepositoryService.Preparation prepared(String id, String state, String error) {
        return new WorkspaceRepositoryService.Preparation(
                id, "owner/repo", id, "base", "abc", "branch", state, error, null);
    }

    private WorkspaceEntity workspace(Long id, Long workspaceTopicId) {
        var workspace = new WorkspaceEntity();
        workspace.setId(id);
        workspace.setProjectId(7L);
        workspace.setTopicId(workspaceTopicId);
        return workspace;
    }
}
