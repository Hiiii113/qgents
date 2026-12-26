package qg.qgent.harness.runtime;

import java.util.List;
import qg.qgent.harness.briefing.BriefingService;
import qg.qgent.harness.briefing.BriefingService.Scope;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.service.AgentRunService;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.service.WorkspaceService;

final class SubagentTools {
    private final WorkContext work;
    private final ChildRuns.Execution execution;
    private final WorkSession session;
    private final WorkspaceService workspaces;
    private final BriefingService briefing;
    private final AgentLoop loop;
    private final AgentRunService runService;

    SubagentTools(
        WorkContext work,
        ChildRuns.Execution execution,
        WorkSession session,
        WorkspaceService workspaces,
        BriefingService briefing,
        AgentLoop loop,
        AgentRunService runService) {
        this.work = work;
        this.execution = execution;
        this.session = session;
        this.workspaces = workspaces;
        this.briefing = briefing;
        this.loop = loop;
        this.runService = runService;
    }

    @Tool(
        name = "start_subagent",
        description =
            "Start an independent background subagent and return its runId immediately. "
                + "Root Agent only; provide clear scope, context, and expected outcome.")
    public ToolOutput startSubagent(
        @ToolParam(description = "Subtask instruction and required context") String instruction,
        @ToolParam(
            description = "Optional initial workspaceId; inherits current selection if omitted",
            required = false)
        String workspaceId) {
        if (instruction == null || instruction.isBlank()) {
            return ToolOutput.error("INVALID_ARGUMENT", "instruction must not be blank");
        }
        Long selected =
            workspaceId == null || workspaceId.isBlank()
                ? session.workspaceId()
                : workspaces
                .require(work.projectId, requiredId(workspaceId))
                .getId();
        return work.children.start(
            execution.run,
            instruction,
            selected,
            text ->
                loop.conversation(
                    briefing.systemPrompt(
                        work.agent,
                        work.actorId,
                        work.projectId,
                        Scope.CHILD,
                        work.direct,
                        false),
                    List.of(
                        new ModelMessage.UserMessage(
                            briefing.userMessage(
                                new BriefingService.UserBriefingRequest(
                                    work.actorId,
                                    work.projectId,
                                    work.topicId,
                                    work.agentId,
                                    Scope.CHILD,
                                    work.direct,
                                    null,
                                    loop.modelName(),
                                    selected,
                                    BriefingService.TaskSource.subagent(work.agentId),
                                    text))))));
    }

    @Tool(
        name = "wait_subagent",
        description =
            "Wait up to 30 seconds for a subagent; returns current status on timeout so you can wait again.")
    public ToolOutput waitSubagent(
        @ToolParam(description = "Subagent runId from start_subagent") String runId,
        @ToolParam(description = "Wait seconds (0-30, default 10)", required = false)
            Integer waitSeconds) {
        return work.children.waitFor(runId, bounded(waitSeconds, 10, 0, 30));
    }

    @Tool(
        name = "get_subagent_result",
        description = "Read a subagent's current status and latest result without waiting.")
    public ToolOutput getSubagentResult(
        @ToolParam(description = "Subagent runId") String runId) {
        return work.children.status(runId, false);
    }

    @Tool(
        name = "message_subagent",
        description =
            "Send additional instructions to a subagent; queues into the active turn if busy, "
                + "or resumes the prior conversation and tool context if finished.")
    public ToolOutput messageSubagent(
        @ToolParam(description = "Subagent runId") String runId,
        @ToolParam(description = "Follow-up instruction or context") String message) {
        return work.children.handoff(runId, message);
    }

    @Tool(
        name = "stop_subagent",
        description = "Stop a specific subagent without cancelling the root run or sibling subagents.")
    public ToolOutput stopSubagent(@ToolParam(description = "Subagent runId") String runId) {
        return work.children.stop(runId);
    }

    @Tool(
        name = "cancel_agent",
        description =
            "Cancel the root run started by a user message; cancellation propagates to its subagents.")
    public ToolOutput cancelAgent(
        @ToolParam(description = "Trigger user messageId") String messageId) {
        int cancelled =
            runService.cancel(
                work.actorId,
                work.projectId,
                work.topicId,
                requiredId(messageId));
        return ToolOutput.ok("Cancelled " + cancelled + " run(s).");
    }

    private Long requiredId(String value) {
        try {
            return Long.valueOf(value == null ? "" : value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid ID");
        }
    }

    private int bounded(Integer value, int fallback, int min, int max) {
        int result = value == null ? fallback : value;
        if (result < min || result > max)
            throw new IllegalArgumentException("Argument out of range: " + min + "-" + max);
        return result;
    }
}
