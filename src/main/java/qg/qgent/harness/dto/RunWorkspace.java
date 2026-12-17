package qg.qgent.harness.dto;

import qg.qgent.workspace.entity.WorkspaceEntity;

/**
 * 运行期间实际使用的工作区摘要；未使用工作区或运行结束后为空。
 */
public record RunWorkspace(
    String workspaceId,
    String name) {

    public static RunWorkspace of(WorkspaceEntity entity) {
        if (entity == null || entity.getId() == null) {
            return null;
        }
        return new RunWorkspace(entity.getId().toString(), "工作区 #" + entity.getId());
    }
}
