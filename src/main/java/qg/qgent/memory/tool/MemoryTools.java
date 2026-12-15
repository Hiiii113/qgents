package qg.qgent.memory.tool;

import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolErrors;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.memory.service.AgentMemoryService;
import qg.qgent.memory.service.ProjectMemoryService;
import qg.qgent.memory.service.TopicMemoryService;

/** 三层记忆的统一入口；身份与写入目标由运行绑定，不能由模型指定。 */
public final class MemoryTools {
    private final ProjectMemoryService projects;
    private final TopicMemoryService groups;
    private final AgentMemoryService agents;
    private final Long actor;
    private final Long projectId;
    private final Long topicId;
    private final Long agentId;
    private final boolean projectWritable;

    public MemoryTools(ProjectMemoryService projects, TopicMemoryService groups,
                       AgentMemoryService agents,
                       Long actor, Long projectId, Long topicId, Long agentId,
                       boolean projectWritable) {
        this.projects = projects;
        this.groups = groups;
        this.agents = agents;
        this.actor = actor;
        this.projectId = projectId;
        this.topicId = topicId;
        this.agentId = agentId;
        this.projectWritable = projectWritable;
    }

    @ParallelTool
    @Tool(
        name = "read_memory",
        description =
            "Read the latest full memory body for scope (project, topic, or agent). "
                + "topic reads the current Topic only; direct chats have no Topic memory. "
                + "Read before editing to preserve unrelated content.")
    public ToolOutput readMemory(
        @ToolParam(description = "project | topic | agent") String scope) {
        return ToolErrors.execute("MEMORY_UNAVAILABLE", "Failed to read memory", () -> {
            requireScope(scope);
            return switch (scope) {
                case "project" -> ToolOutput.ok(projects.get(actor, projectId).getContent());
                case "agent" -> ToolOutput.ok(agents.view(projectId, agentId));
                case "topic" -> {
                    Long source = currentTopic();
                    groups.requireMember(actor, projectId, source);
                    yield ToolOutput.ok(groups.readWithRevision(projectId, source).content());
                }
                default -> throw new IllegalStateException("Unexpected scope: " + scope);
            };
        });
    }

    @Tool(
        name = "edit_memory",
        description =
            "Make a surgical in-place edit by replacing a unique exact anchor (pass empty replacement to delete). "
                + "Call read_memory first to preserve unrelated content. "
                + "project: root Agent in a Topic with explicit project admin approval. "
                + "topic: current Topic members only (no direct chats); record dated decisions, member requirements, "
                + "and in-progress items, and prune stale entries. "
                + "agent: own private memory for long-term user preferences and role only.")
    public ToolOutput editMemory(
        @ToolParam(description = "project | topic | agent") String scope,
        @ToolParam(description = "Unique exact text snippet to match") String anchor,
        @ToolParam(description = "Replacement text; pass empty string to delete") String replacement) {
        if (anchor == null || anchor.isBlank() || replacement == null) {
            return ToolOutput.error(
                "INVALID_ARGUMENT", "anchor must not be blank and replacement must not be null");
        }
        return mutate(scope, anchor, replacement, true);
    }

    @Tool(
        name = "write_memory",
        description =
            "Create or rewrite an entire memory document; prefer edit_memory for partial edits to preserve unrelated content. "
                + "Same permissions as edit_memory (current Topic only, no cross-Topic writes; project memory requires explicit project admin approval). "
                + "For topic memory, use three level-2 sections (decisions & norms, member requirements & preferences, in progress), "
                + "date entries, and remove outdated items. For agent memory, store only long-term preferences/role with user consent. "
                + "Report updated only after success.")
    public ToolOutput writeMemory(
        @ToolParam(description = "project | topic | agent") String scope,
        @ToolParam(description = "Full memory content") String content) {
        if (content == null || (!"agent".equals(scope) && content.isBlank())) {
            return ToolOutput.error("INVALID_ARGUMENT", "content must not be blank");
        }
        return mutate(scope, null, content, false);
    }

    private ToolOutput mutate(String scope, String anchor, String content, boolean edit) {
        return ToolErrors.execute("MEMORY_UNAVAILABLE", "Failed to write memory", () -> {
            requireScope(scope);
            return switch (scope) {
                case "project" -> {
                    if (!projectWritable || topicId == null) {
                        yield ToolOutput.error(
                            "MEMORY_WRITE_FORBIDDEN",
                            "Project memory can only be written by a root Agent in a Topic with project admin permission");
                    }
                    if (edit) projects.edit(actor, projectId, anchor, content);
                    else projects.update(actor, projectId, content);
                    yield ToolOutput.ok(edit ? "Updated project memory." : "Saved project memory.");
                }
                case "topic" -> {
                    Long current = currentTopic();
                    groups.requireMember(actor, projectId, current);
                    long revision = edit
                        ? groups.edit(projectId, current, anchor, content)
                        : groups.writeByAgent(projectId, current, content);
                    yield ToolOutput.ok(
                        (edit ? "Updated" : "Saved") + " topic memory (revision " + revision + ").");
                }
                case "agent" -> {
                    if (edit) agents.edit(projectId, agentId, anchor, content);
                    else agents.save(projectId, agentId, content);
                    // 不回显全文：正文已在本次调用的参数里，需要时用 read_memory 读取。
                    yield ToolOutput.ok(edit ? "Updated agent memory." : "Saved agent memory.");
                }
                default -> throw new IllegalStateException("Unexpected scope: " + scope);
            };
        });
    }

    private Long currentTopic() {
        if (topicId == null) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST,
                "MEMORY_TOPIC_REQUIRED",
                "Direct chats have no Topic memory");
        }
        return topicId;
    }

    private void requireScope(String scope) {
        if (!"project".equals(scope) && !"topic".equals(scope) && !"agent".equals(scope)) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "scope must be project, topic, or agent");
        }
    }
}
