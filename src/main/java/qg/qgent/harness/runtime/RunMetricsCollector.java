package qg.qgent.harness.runtime;

import java.util.concurrent.atomic.AtomicReference;
import qg.qgent.harness.model.ModelClient;
import qg.qgent.harness.runtime.AgentLoop.Metrics;

final class RunMetricsCollector {
    private final long startedAt = System.nanoTime();
    private final AtomicReference<Long> firstTokenMs = new AtomicReference<>();
    private ModelClient.Usage totalUsage = ModelClient.Usage.ZERO;
    private long modelTimeMs;
    private long toolTimeMs;
    private int totalToolCalls;
    private int failedToolCalls;

    void addUsage(ModelClient.Usage usage) {
        totalUsage = totalUsage.plus(usage);
    }

    void addModelNanos(long elapsedNanos) {
        modelTimeMs += Math.max(0L, elapsedNanos / 1_000_000L);
    }

    void addToolMs(long elapsedMs) {
        toolTimeMs += elapsedMs;
    }

    void addTools(int total, int failed) {
        totalToolCalls += total;
        failedToolCalls += failed;
    }

    void recordFirstToken() {
        firstTokenMs.compareAndSet(null, elapsedMs(startedAt));
    }

    Metrics snapshot() {
        return new Metrics(
            totalUsage.promptTokens(),
            totalUsage.completionTokens(),
            totalUsage.cachedTokens(),
            totalUsage.reasoningTokens(),
            firstTokenMs.get(),
            modelTimeMs,
            toolTimeMs,
            totalToolCalls,
            failedToolCalls);
    }

    static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
