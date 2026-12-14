package qg.qgent.harness.dto;

import qg.qgent.workspace.entity.WorkspaceEntity;

/**
 * 运行期间实际使用的工作区摘要；未使用工作区或运行结束后为空。
 */
public record RunWorkspace(
    String workspaceId,
    String name,
    boolean isDefault) {

    public static RunWorkspace of(WorkspaceEntity entity) {
        if (entity == null || entity.getId() == null) {
            return null;
        }
        boolean defaultWorkspace = Boolean.TRUE.equals(entity.getIsDefault());
        String label = defaultWorkspace ? "默认工作区" : "工作区 #" + entity.getId();
        return new RunWorkspace(entity.getId().toString(), label, defaultWorkspace);
    }
}
