package qg.qgent.harness.runtime;

import qg.qgent.harness.entity.AgentRunEntity;
import qg.qgent.harness.entity.RunStatus;
import qg.qgent.harness.model.ModelMessage;
import qg.qgent.harness.model.ModelMessage.UserMessage;
import qg.qgent.harness.runtime.ChildRuns.Execution;
import qg.qgent.harness.tool.ToolOutput;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 子 Agent 容量、停止请求与完成通知共用一把锁。
 */
final class ChildRunRegistry implements AgentLoop.UpdateSource {
    // 注入父 Agent 历史的结果上限（含截断标记）；完整结果仍保存在子运行记录里。
    private static final int NOTIFIED_RESULT_LIMIT = 4000;
    private static final long SETTLEMENT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final String NOTIFIED_RESULT_TRUNCATED =
        "\n...[truncated; full result saved in subagent run record]";

    private final int limit;
    private final BooleanSupplier rootCancelled;

    private final Map<Long, Execution> children = new ConcurrentHashMap<>();
    private final Set<Long> cancelledCommands = ConcurrentHashMap.newKeySet();

    private final Object lock = new Object();
    private final Map<Long, ModelMessage> notifications = new LinkedHashMap<>();
    // 与 notifications 同一把锁，保证最终通知与“没有活动子 Agent”同时可见。
    private int active;
    private boolean settlementFailed;
    private volatile boolean closing;

    ChildRunRegistry(int limit, BooleanSupplier rootCancelled) {
        this.limit = limit;
        this.rootCancelled = rootCancelled;
    }

    Execution execution(Long runId) {
        return children.get(runId);
    }

    boolean reserve(Execution child) {
        synchronized (child) {
            synchronized (lock) {
                if (!hasCapacity()) return false;
                active++;
                child.holdReservation();
                children.put(child.run.getId(), child);
                return true;
            }
        }
    }

    boolean reserveContinuation(Execution child) {
        synchronized (child) {
            synchronized (lock) {
                if (!hasCapacity()) return false;
                active++;
                child.holdReservation();
                cancelledCommands.remove(child.run.getId());
                return true;
            }
        }
    }

    boolean hasCapacity() {
        synchronized (lock) {
            return !closing && !rootCancelled.getAsBoolean() && active < limit;
        }
    }

    boolean requestStop(Execution child) {
        synchronized (lock) {
            if (!child.isBusy() || child.isStopRequested()) return false;
            child.requestStop();
            return true;
        }
    }

    boolean markCommandsCancelled(Long runId) {
        return cancelledCommands.add(runId);
    }

    void cancelAll(Consumer<Execution> cancel) {
        children.values().forEach(cancel);
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /**
     * 根运行收尾：等待全部子 Agent 结算。
     */
    boolean awaitIdle() {
        long deadline = System.nanoTime() + SETTLEMENT_TIMEOUT_NANOS;
        boolean interrupted = false;
        try {
            synchronized (lock) {
                while (active > 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return false;
                    try {
                        TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                    } catch (InterruptedException exception) {
                        interrupted = true;
                    }
                }
                return !settlementFailed;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    void close() {
        closing = true;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    ToolOutput status(Execution child, boolean waiting) {
        if (!waiting) consumeNotification(child.run.getId());
        StringBuilder out = new StringBuilder();
        out.append("Subagent ")
            .append(child.run.getId())
            .append(" status=")
            .append(child.run.getStatus().name());
        if (waiting) {
            out.append(" (still running; call wait_subagent again to continue waiting)");
        }
        // 反复查询与完成通知使用同一上限，避免重复注入超大子结果。
        String bounded = boundedResult(child.run.getResult());
        if (!bounded.isEmpty()) {
            out.append('\n').append(bounded);
        } else {
            out.append('.');
        }
        return ToolOutput.ok(out.toString());
    }

    boolean consumeNotification(Long childRunId) {
        synchronized (lock) {
            return notifications.remove(childRunId) != null;
        }
    }

    void failSettlement(Execution child, Throwable failure) {
        synchronized (child) {
            synchronized (lock) {
                settlementFailed = true;
                if (child.releaseReservation()) active--;
                child.finishTurn(failure);
                lock.notifyAll();
            }
        }
    }

    boolean publishFinish(Execution child) {
        synchronized (child) {
            synchronized (lock) {
                if ((rootCancelled.getAsBoolean() || child.isStopRequested())
                    && child.run.getStatus() != RunStatus.CANCELLED) {
                    return false;
                }
                notifications.put(
                    child.run.getId(),
                    new UserMessage(
                        "<subagent_notification source=\"subagent\" run_id=\""
                            + child.run.getId()
                            + "\" status=\""
                            + child.run.getStatus()
                            + "\">\nSubagent "
                            + child.run.getId()
                            + " finished with status "
                            + child.run.getStatus()
                            + ".\nResult:\n"
                            + boundedResult(child.run.getResult())
                            + "\n</subagent_notification>"));
                if (child.releaseReservation()) active--;
                child.finishTurn(null);
                lock.notifyAll();
                return true;
            }
        }
    }

    /**
     * 只截断注入父 Agent 历史或状态读取的那份结果；子运行记录保留完整正文。
     */
    private static String boundedResult(String result) {
        if (result == null) return "";
        if (result.length() <= NOTIFIED_RESULT_LIMIT) return result;
        int cut = NOTIFIED_RESULT_LIMIT - NOTIFIED_RESULT_TRUNCATED.length();
        // 不劈开 UTF-16 代理对（emoji 等），否则父历史里会留下半个字符。
        if (Character.isHighSurrogate(result.charAt(cut - 1))
            && Character.isLowSurrogate(result.charAt(cut))) {
            cut--;
        }
        return result.substring(0, cut) + NOTIFIED_RESULT_TRUNCATED;
    }

    @Override
    public List<ModelMessage> drain() {
        synchronized (lock) {
            if (notifications.isEmpty()) return List.of();
            List<ModelMessage> result = new ArrayList<>(notifications.values());
            notifications.clear();
            return result;
        }
    }

    @Override
    public List<ModelMessage> awaitNext() {
        synchronized (lock) {
            while (notifications.isEmpty()
                && active > 0
                && !closing
                && !rootCancelled.getAsBoolean()) {
                try {
                    lock.wait();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return List.of();
                }
            }
        }
        return drain();
    }

    /**
     * 汇总所有子运行的用量和耗时，供根运行结算时一并记账。
     */
    AgentLoop.Metrics totalMetrics() {
        AgentLoop.Metrics sum = AgentLoop.Metrics.ZERO;
        for (Execution child : children.values()) {
            AgentRunEntity run = child.run;
            sum =
                sum.plus(
                    new AgentLoop.Metrics(
                        run.getPromptTokens() == null ? 0L : run.getPromptTokens(),
                        run.getCompletionTokens() == null ? 0L : run.getCompletionTokens(),
                        run.getCachedTokens() == null ? 0L : run.getCachedTokens(),
                        run.getReasoningTokens() == null ? 0L : run.getReasoningTokens(),
                        null,
                        run.getModelTimeMs() == null ? 0L : run.getModelTimeMs(),
                        run.getToolTimeMs() == null ? 0L : run.getToolTimeMs(),
                        run.getToolCalls() == null ? 0 : run.getToolCalls(),
                        run.getFailedToolCalls() == null ? 0 : run.getFailedToolCalls()));
        }
        return sum;
    }
}
