package qg.qgent.workspace.tool;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.*;

class WorkspaceToolsTest {
    private final WorkspaceService workspaces = mock(WorkspaceService.class);
    private final WorkspaceRepositoryService repositories = mock(WorkspaceRepositoryService.class);
    private final WorkSession session = mock(WorkSession.class);
    private final WorkspaceTools tools = new WorkspaceTools(1L, 7L, workspaces, repositories, null, session);

    @BeforeEach
    void setUp() {
        when(session.workspaceId()).thenReturn(11L);
        when(session.ensure()).thenReturn(11L);
    }

    @Test
    void listIncludesRepositoriesWithoutStartingSandbox() {
        var first = workspace(11L, true);
        var second = workspace(12L, false);
        var repository = new WorkspaceRepositoryService.RepositoryView("42", "owner/repo", "42", "branch", "abc", "READY", true, true);
        when(workspaces.list(7L)).thenReturn(List.of(first, second));
        when(repositories.list(7L, first)).thenReturn(List.of(repository));
        var result = tools.listWorkspaces();
        assertThat(result).containsEntry("currentWorkspaceId", "11");
        var items = (List<Map<String, Object>>) result.get("workspaces");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsEntry("workspaceId", "11").containsEntry("isDefault", true).containsEntry("selected", true).containsEntry("repositories", List.of(repository));
        assertThat(items.get(1)).containsEntry("workspaceId", "12").containsEntry("selected", false);
        verify(session, never()).ensure();
        verify(session, never()).ensure(anyLong());
        when(session.workspaceId()).thenReturn(null);
        assertThat(tools.listWorkspaces()).containsEntry("currentWorkspaceId", null);
    }

    @Test
    void validatesWholeBatchBeforeCreatingResources() {
        assertThatThrownBy(() -> tools.prepareWorkspace(null, true, " ", specs(repository("42")))).hasMessageContaining("任务意图不能为空");
        assertThatThrownBy(() -> tools.prepareWorkspace(null, true, "隔离任务", List.of())).hasMessageContaining("至少指定一个仓库");
        assertThatThrownBy(() -> tools.prepareWorkspace("11", true, "隔离任务", specs(repository("42")))).hasMessageContaining("不能指定 workspaceId");
        assertThatThrownBy(() -> tools.prepareWorkspace(null, true, "任务", specs((WorkspaceTools.RepositorySpec) null))).hasMessageContaining("仓库条目不能为空");
        assertThatThrownBy(() -> tools.prepareWorkspace(null, false, null, specs(repository("abc")))).hasMessageContaining("资源 ID 无效");
        verifyNoInteractions(workspaces, repositories);
        verify(session, never()).ensure(anyLong());
    }

    @Test
    void prepareWorkspaceSchemaDescribesRepositoryFieldsAndRejectsNumericOnes() throws Exception {
        var json = new ObjectMapper();
        var registry = new ToolRegistry(json);
        registry.register(tools);
        var callback = registry.callbacks().stream().filter(item -> item.name().equals("prepare_workspace")).findFirst().orElseThrow();
        var nested = json.readTree(callback.inputSchema()).at("/properties/repositories/items");
        assertThat(nested.at("/type").asText()).isEqualTo("object");
        assertThat(nested.at("/properties")).hasSize(3);
        assertThat(nested.at("/required")).extracting(node -> node.asText()).containsExactly("providerRepositoryId");
        assertThat(nested.at("/additionalProperties").asBoolean()).isFalse();
        assertThat(nested.at("/properties/providerRepositoryId/description").asText()).contains("十进制字符串");
        assertThat(nested.at("/properties/base/description").asText()).contains("起始提交");
        assertThat(nested.at("/properties/branch/description").asText()).contains("分支");
        assertThatThrownBy(() -> callback.call("{\"repositories\":[{\"providerRepositoryId\":43}]}")).hasMessageContaining("providerRepositoryId 必须是十进制字符串");
        assertThatThrownBy(() -> callback.call("{\"repositories\":[{\"providerRepositoryId\":\"42\",\"base\":7}]}")).hasMessageContaining("base 必须是字符串");
    }

    @Test
    void prepareWorkspaceBindsNestedRepositoryArgumentsThroughTheRegistry() throws Exception {
        var current = workspace(11L, true);
        when(workspaces.require(7L, 11L)).thenReturn(current);
        when(repositories.prepare(1L, 7L, current, 42L, "main", "task")).thenReturn(prepared("42", "READY", null));
        var json = new ObjectMapper();
        var registry = new ToolRegistry(json);
        registry.register(tools);
        var callback = registry.callbacks().stream().filter(item -> item.name().equals("prepare_workspace")).findFirst().orElseThrow();
        var result = json.readTree(callback.call(
            "{\"workspaceId\":\"11\",\"repositories\":[{\"providerRepositoryId\":\"42\",\"base\":\"main\",\"branch\":\"task\"}]}"));
        assertThat(result.at("/ok").asBoolean()).isTrue();
        assertThat(result.at("/repositories/0/providerRepositoryId").asText()).isEqualTo("42");
        verify(repositories).prepare(1L, 7L, current, 42L, "main", "task");
    }

    @Test
    void createsIsolatedWorkspaceAndReportsPartialFailure() {
        var created = workspace(21L, false);
        when(workspaces.create(7L)).thenReturn(created);
        when(repositories.prepare(1L, 7L, created, 42L, null, null)).thenReturn(prepared("42", "READY", null));
        when(repositories.prepare(1L, 7L, created, 43L, "release", null)).thenReturn(prepared("43", "FAILED", "指定的基线不存在"));
        var result = tools.prepareWorkspace(null, true, "隔离任务", specs(repository("42"), repository("43", "release", null)));
        assertThat(result).containsEntry("workspaceId", "21").containsEntry("errorCode", "WORKSPACE_REPOSITORY_NOT_READY");
        var items = (List<Map<String, Object>>) result.get("repositories");
        assertThat(items.get(0)).containsEntry("state", "READY").containsEntry("head", "abc").containsEntry("baseCommit", "base");
        assertThat(items.get(1)).containsEntry("state", "FAILED").containsEntry("error", "指定的基线不存在");
        verify(session).select(21L);
    }

    @Test
    void preparesCurrentSpecifiedOrDefaultWorkspaceWithoutCreatingOrSelecting() {
        var current = workspace(11L, true);
        when(workspaces.require(7L, 11L)).thenReturn(current);
        when(workspaces.defaultWorkspace(7L)).thenReturn(current);
        when(repositories.prepare(1L, 7L, current, 42L, "main", "task")).thenReturn(new WorkspaceRepositoryService.Preparation("42", "owner/repo", "42", "base", "head", "original", "READY", null, "复用已有工作树"));
        for (String selected : new String[]{null, "11"}) {
            var result = tools.prepareWorkspace(selected, false, null, specs(repository("42", "main", "task")));
            assertThat(result).containsEntry("ok", true).containsEntry("workspaceId", "11");
            assertThat(((List<Map<String, Object>>) result.get("repositories")).getFirst()).containsEntry("note", "复用已有工作树").containsEntry("head", "head").containsEntry("branch", "original");
        }
        when(session.workspaceId()).thenReturn(null);
        assertThat(tools.prepareWorkspace(null, null, null, specs(repository("42", "main", "task")))).containsEntry("ok", true);
        verify(workspaces, never()).create(anyLong());
        verify(session, never()).select(anyLong());
    }

    @Test
    void sandboxFailureReportsNotStartedRepositoriesAndDoesNotSelect() {
        var created = workspace(21L, false);
        when(workspaces.create(7L)).thenReturn(created);
        when(session.ensure(21L)).thenThrow(new IllegalStateException("无法启动沙箱"));
        var result = tools.prepareWorkspace(null, true, "隔离任务", specs(repository("42")));
        assertThat(result).containsEntry("workspaceId", "21").containsEntry("errorCode", "WORKSPACE_ENVIRONMENT_FAILED");
        assertThat(((List<Map<String, Object>>) result.get("repositories")).getFirst()).containsEntry("state", "NOT_STARTED");
        verifyNoInteractions(repositories);
        verify(session, never()).select(anyLong());
    }

    @Test
    void unexpectedErrorKeepsCompletedItemsAndStopsRemainingWork() {
        var created = workspace(21L, false);
        when(workspaces.create(7L)).thenReturn(created);
        when(repositories.prepare(1L, 7L, created, 42L, null, null)).thenReturn(prepared("42", "READY", null));
        when(repositories.prepare(1L, 7L, created, 43L, null, null)).thenThrow(new IllegalStateException("无法保存仓库准备记录"));
        var result = tools.prepareWorkspace(null, true, "隔离任务", specs(repository("42"), repository("43"), repository("44")));
        assertThat(result).containsEntry("errorCode", "WORKSPACE_REPOSITORY_PREPARATION_FAILED");
        assertThat((List<Map<String, Object>>) result.get("repositories")).extracting(item -> item.get("state")).containsExactly("READY", "FAILED", "NOT_STARTED");
        verify(repositories, never()).prepare(1L, 7L, created, 44L, null, null);
    }

    @Test
    void useWorkspaceRequiresProjectOwnershipAndDoesNotStartSandbox() {
        when(workspaces.require(7L, 12L)).thenReturn(workspace(12L, false));
        assertThat(tools.useWorkspace("12")).containsEntry("workspaceId", "12");
        verify(session).select(12L);
        verify(session, never()).ensure(anyLong());
    }

    private static List<WorkspaceTools.RepositorySpec> specs(WorkspaceTools.RepositorySpec... specifications) {
        return java.util.Arrays.asList(specifications);
    }

    private static WorkspaceTools.RepositorySpec repository(String id) {
        return new WorkspaceTools.RepositorySpec(id, null, null);
    }

    private static WorkspaceTools.RepositorySpec repository(String id, String base, String branch) {
        return new WorkspaceTools.RepositorySpec(id, base, branch);
    }

    private WorkspaceRepositoryService.Preparation prepared(String id, String state, String error) {
        return new WorkspaceRepositoryService.Preparation(id, "owner/repo", id, "base", "abc", "branch", state, error, null);
    }

    private WorkspaceEntity workspace(Long id, boolean isDefault) {
        var workspace = new WorkspaceEntity();
        workspace.setId(id);
        workspace.setProjectId(7L);
        workspace.setIsDefault(isDefault);
        return workspace;
    }
}
