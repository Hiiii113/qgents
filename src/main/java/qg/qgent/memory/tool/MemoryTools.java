package qg.qgent.memory.tool;

import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.chat.service.CrossGroupAccessService;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.GroupMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;

/** 三层记忆的统一入口；身份与写入目标由运行绑定，不能由模型指定。 */
public final class MemoryTools {
    private final ProjectMemoryService projects;
    private final GroupMemoryService groups;
    private final AgentMemoryService agents;
    private final CrossGroupAccessService access;
    private final Long actor;
    private final Long projectId;
    private final Long groupId;
    private final Long agentId;
    private final boolean projectWritable;

    public MemoryTools(ProjectMemoryService projects, GroupMemoryService groups,
                       AgentMemoryService agents, CrossGroupAccessService access,
                       Long actor, Long projectId, Long groupId, Long agentId,
                       boolean projectWritable) {
        this.projects = projects;
        this.groups = groups;
        this.agents = agents;
        this.access = access;
        this.actor = actor;
        this.projectId = projectId;
        this.groupId = groupId;
        this.agentId = agentId;
        this.projectWritable = projectWritable;
    }

    @ParallelTool
    @Tool(name = "read_memory", description = "读取最新记忆全文。scope 为 project、group 或 agent。group 省略 groupId 读当前群，指定时须提问用户和 Agent 都属于目标群；私聊须显式指定目标群。修改前先读取，保留无关内容。")
    public ToolResult readMemory(
        @ToolParam(description = "project | group | agent") String scope,
        @ToolParam(description = "仅 scope=group 可指定目标群 ID", required = false) String groupId) {
        return ToolErrors.call("MEMORY_UNAVAILABLE", "记忆读取失败", () -> {
            requireScope(scope);
            if (groupId != null && !"group".equals(scope))
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "仅 scope=group 支持 groupId");
            ToolResult result = ToolResult.ok();
            switch (scope) {
                case "project" -> {
                    var memory = projects.get(actor, projectId);
                    result.put("content", memory.getContent());
                    result.put("updatedAt", memory.getUpdatedAt() == null ? null : memory.getUpdatedAt().toString());
                }
                case "agent" -> result.put("content", agents.view(projectId, agentId));
                case "group" -> {
                    Long source = sourceGroup(groupId);
                    if (groupId != null) {
                        var denial = access.check(projectId, source, actor, agentId);
                        if (denial != null) return ToolResult.error(denial.name(), "无法读取目标群：" + denial.name());
                    } else groups.requireMember(actor, projectId, source);
                    var memory = groups.readWithRevision(projectId, source);
                    result.put("group", source.toString());
                    result.put("content", memory.content());
                    result.put("revision", memory.revision());
                    result.put("updatedAt", memory.updatedAt() == null ? null : memory.updatedAt().toString());
                }
            }
            return result;
        });
    }

    @Tool(name = "edit_memory", description = "局部唯一匹配增删改记忆。先 read_memory，anchor 必须唯一且准确，replacement 为空表示删除。project 仅非私聊主 Agent 且项目管理员可写；group 仅当前非私聊群且须群成员；agent 只写自身。项目记忆须管理员明确同意；群记忆记录决策、成员要求与进行中事项，清理过时内容；私有记忆只记用户对你的长期要求、分工和偏好，不记群内内容或临时进展。")
    public ToolResult editMemory(
        @ToolParam(description = "project | group | agent") String scope,
        @ToolParam(description = "唯一匹配的原文片段") String anchor,
        @ToolParam(description = "替换文本，删除时传空字符串") String replacement) {
        if (anchor == null || anchor.isBlank() || replacement == null)
            return ToolResult.error("INVALID_ARGUMENT", "anchor 不能为空，replacement 不能为 null");
        return mutate(scope, anchor, replacement, true);
    }

    @Tool(name = "write_memory", description = "首次创建或整篇重写记忆；局部修改用 edit_memory，保留无关内容。权限与 edit_memory 相同，不能写其他群。项目记忆须管理员明确同意；群记忆使用群内决策与规范、成员要求与偏好、当前进行中三个二级分区，各条带日期并删除过时事项；私有记忆只记长期要求、分工与偏好，未经明确要求须先取得用户同意。成功后才可说已更新。")
    public ToolResult writeMemory(
        @ToolParam(description = "project | group | agent") String scope,
        @ToolParam(description = "完整正文") String content) {
        if (content == null || (!"agent".equals(scope) && content.isBlank()))
            return ToolResult.error("INVALID_ARGUMENT", "content 不能为空");
        return mutate(scope, null, content, false);
    }

    private ToolResult mutate(String scope, String anchor, String content, boolean edit) {
        return ToolErrors.call("MEMORY_UNAVAILABLE", "记忆写入失败", () -> {
            requireScope(scope);
            ToolResult result = ToolResult.ok();
            switch (scope) {
                case "project" -> {
                    if (!projectWritable || groupId == null)
                        return ToolResult.error("MEMORY_WRITE_FORBIDDEN", "项目记忆仅非私聊的主 Agent 可写，且须项目管理员权限");
                    var saved = edit ? projects.edit(actor, projectId, anchor, content)
                        : projects.update(actor, projectId, content);
                    result.put("updatedAt", saved.getUpdatedAt().toString());
                }
                case "group" -> {
                    Long current = currentGroup();
                    groups.requireMember(actor, projectId, current);
                    result.put("revision", edit ? groups.edit(projectId, current, anchor, content)
                        : groups.writeByAgent(projectId, current, content));
                }
                case "agent" -> {
                    if (edit) agents.edit(projectId, agentId, anchor, content);
                    else agents.save(projectId, agentId, content);
                    // 不回显全文：正文已在本次调用的参数里，需要时用 read_memory 读取。
                    result.put("updated", true);
                }
            }
            return result;
        });
    }

    private Long sourceGroup(String requested) {
        if (requested == null) return currentGroup();
        try {
            return Long.valueOf(requested);
        } catch (NumberFormatException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "GROUP_ID_INVALID", "groupId 必须是群 ID");
        }
    }

    private Long currentGroup() {
        if (groupId == null) throw new ApiException(HttpStatus.BAD_REQUEST, "MEMORY_GROUP_REQUIRED", "私聊没有当前群；读取群记忆须指定 groupId，不能写群记忆");
        return groupId;
    }

    private void requireScope(String scope) {
        if (!"project".equals(scope) && !"group".equals(scope) && !"agent".equals(scope))
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "scope 必须为 project、group 或 agent");
    }
}
