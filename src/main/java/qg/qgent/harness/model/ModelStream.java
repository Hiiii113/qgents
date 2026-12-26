package qg.qgent.harness.model;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import qg.qgent.harness.entity.FailureCode;

/**
 * 一轮模型流的截止时间与取消信号。传输层负责在 await 退出后关闭未完成的请求。
 */
public final class ModelStream {
    private static final long CANCELLATION_CHECK_NANOS = Duration.ofMillis(10).toNanos();
    private static final long INITIAL_BACKOFF_NANOS = Duration.ofMillis(50).toNanos();
    private static final int MAX_RETRIES = 2;

    private final BooleanSupplier cancelled;
    private final long deadline;

    private ModelStream(BooleanSupplier cancelled, Duration timeout) {
        this.cancelled = cancelled;
        this.deadline = System.nanoTime() + timeout.toNanos();
    }

    static ModelClient.Reply run(
        ModelClient client,
        ModelClient.Request request,
        Consumer<String> textDelta,
        BooleanSupplier cancelled,
        Duration timeout) {
        ModelStream stream = new ModelStream(cancelled, timeout);
        AtomicBoolean emitted = new AtomicBoolean();
        Consumer<String> emit = text -> {
            if (text == null || text.isEmpty()) return;
            emitted.set(true);
            textDelta.accept(text);
        };
        for (int retry = 0; ; retry++) {
            stream.remainingNanos();
            try {
                ModelClient.Reply reply = client.streamAttempt(request, emit, stream);
                if (emitted.get() || retry == MAX_RETRIES || !empty(reply)) return reply;
            } catch (ModelFailureException failure) {
                stream.checkCancelled();
                if (emitted.get() || retry == MAX_RETRIES || !failure.code().upstreamRetryable()) {
                    throw failure;
                }
                if (failure.code() == FailureCode.UPSTREAM_TIMEOUT) {
                    if (retry != 0) throw failure;
                    // 保留原有的首包超时补偿。限流及网络错误的重试共用同一个截止时间。
                    ModelStream timeoutRetry = new ModelStream(cancelled, timeout);
                    timeoutRetry.checkCancelled();
                    return client.streamAttempt(request, emit, timeoutRetry);
                }
            }
            stream.backoff(INITIAL_BACKOFF_NANOS << retry);
        }
    }

    private static boolean empty(ModelClient.Reply reply) {
        return reply != null
            && "stop".equals(reply.finishReason())
            && reply.message().text().isEmpty()
            && reply.message().toolCalls().isEmpty();
    }

    public boolean isCancelled() {
        return Thread.currentThread().isInterrupted() || cancelled.getAsBoolean();
    }

    public <T> T await(CompletableFuture<T> pending) {
        for (;;) {
            try {
                return pending.get(
                    Math.min(remainingNanos(), CANCELLATION_CHECK_NANOS), TimeUnit.NANOSECONDS);
            } catch (TimeoutException ignored) {
                // 始终检查整轮截止时间，即使上游还没返回响应头。
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof RuntimeException exception) throw exception;
                if (cause instanceof Error error) throw error;
                throw new CompletionException(cause);
            }
        }
    }

    private void backoff(long delayNanos) {
        long until = System.nanoTime() + delayNanos;
        try {
            for (long delay = until - System.nanoTime(); delay > 0; delay = until - System.nanoTime()) {
                TimeUnit.NANOSECONDS.sleep(
                    Math.min(delay, Math.min(remainingNanos(), CANCELLATION_CHECK_NANOS)));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
    }

    private long remainingNanos() {
        checkCancelled();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new ModelFailureException(FailureCode.UPSTREAM_TIMEOUT, null);
        }
        return remaining;
    }

    private void checkCancelled() {
        if (isCancelled()) throw new CancellationException();
    }
}
