package qg.qgent.workspace.service;

import java.util.ArrayList;
import java.util.List;

/**
 * 单个 Agent 对话的工作区会话：记录当前 Workspace，并按需取得写租约或准备沙箱环境。
 * <p>
 * 工具只通过这个接口使用工作区；写租约、沙箱懒启动、取消拦截与跨子 Agent 复用由 Harness 实现（WorkspaceSession）。
 */
public interface WorkSession {

    /**
     * 当前选中的 Workspace；尚未选择时为 null。
     */
    Long workspaceId();

    /**
     * 解析当前可只读访问的 Workspace；不存在时返回 null，
     * 不创建记录、目录、写租约或沙箱。
     */
    Long readableWorkspaceId();

    /**
     * 用当前选择准备代码环境；未选择时沿用或懒创建当前会话自己的 Workspace。
     */
    Long ensure();

    /**
     * 准备指定 Workspace 的代码环境，不改变当前选择。
     */
    Long ensure(Long workspaceId);

    /**
     * 为当前工作区取得独占写租约，但不启动沙箱容器。
     */
    Long ensureLease();

    /**
     * 切换当前选择。
     */
    void select(Long workspaceId);

    /**
     * 将输入路径解析为相对 Workspace 根的规范路径，拒绝绝对路径与越出根目录的 {@code ..}。
     */
    static String resolveDirectory(String base, String directory) {
        String input =
            directory == null || directory.isBlank()
                ? "."
                : directory.trim().replace('\\', '/');
        if (input.startsWith("/") || input.matches("^[A-Za-z]:/.*") || input.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Working directory must stay inside workspace");
        }
        List<String> parts = new ArrayList<>();
        for (String item : (base == null ? "." : base).split("/")) {
            if (!item.isBlank() && !".".equals(item)) parts.add(item);
        }
        for (String item : input.split("/")) {
            if (item.isBlank() || ".".equals(item)) continue;
            if ("..".equals(item)) {
                if (parts.isEmpty()) throw new IllegalArgumentException("Working directory must stay inside workspace");
                parts.remove(parts.size() - 1);
            } else {
                parts.add(item);
            }
        }
        return parts.isEmpty() ? "." : String.join("/", parts);
    }
}
