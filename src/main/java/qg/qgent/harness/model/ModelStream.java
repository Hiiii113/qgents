package qg.qgent.harness.model;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qg.qgent.harness.entity.FailureCode;

/**
 * 一轮模型流的截止时间、退避重试与取消信号。传输层负责在 await 退出后关闭未完成的请求。
 */
public final class ModelStream {
    private static final Logger log = LoggerFactory.getLogger(ModelStream.class);
    private static final long CANCELLATION_CHECK_NANOS = Duration.ofMillis(10).toNanos();

    public record RetryPolicy(int maxRetries, Duration initialBackoff, Duration maxBackoff) {
        public static final int DEFAULT_MAX_RETRIES = 5;
        public static final Duration DEFAULT_INITIAL_BACKOFF = Duration.ofSeconds(1);
        public static final Duration DEFAULT_MAX_BACKOFF = Duration.ofSeconds(16);
        public static final RetryPolicy DEFAULT =
            new RetryPolicy(DEFAULT_MAX_RETRIES, DEFAULT_INITIAL_BACKOFF, DEFAULT_MAX_BACKOFF);

        public RetryPolicy {
            if (maxRetries < 0) {
                throw new IllegalArgumentException("model-max-retries 不能小于 0");
            }
            if (initialBackoff == null || initialBackoff.isNegative()) {
                throw new IllegalArgumentException("initialBackoff 不能为负");
            }
            if (maxBackoff == null || maxBackoff.compareTo(initialBackoff) < 0) {
                throw new IllegalArgumentException("maxBackoff 不能小于 initialBackoff");
            }
        }

        public static RetryPolicy withMaxRetries(int maxRetries) {
            return new RetryPolicy(maxRetries, DEFAULT_INITIAL_BACKOFF, DEFAULT_MAX_BACKOFF);
        }

        long backoffNanos(int retryIndex) {
            long initial = initialBackoff.toNanos();
            long max = maxBackoff.toNanos();
            if (initial == 0L || max == 0L) {
                return 0L;
            }
            int shift = Math.min(retryIndex, 30);
            long base = initial >= (max >> shift) ? max : initial << shift;
            long capped = Math.min(base, max);
            double jitter = 0.8 + ThreadLocalRandom.current().nextDouble(0.4);
            return Math.max(1L, Math.min(max, Math.round(capped * jitter)));
        }
    }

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
        return run(client, request, textDelta, cancelled, timeout, client.retryPolicy());
    }

    static ModelClient.Reply run(
        ModelClient client,
        ModelClient.Request request,
        Consumer<String> textDelta,
        BooleanSupplier cancelled,
        Duration timeout,
        RetryPolicy policy) {
        RetryPolicy effective = policy == null ? RetryPolicy.DEFAULT : policy;
        ModelStream stream = new ModelStream(cancelled, timeout);
        for (int retry = 0; ; retry++) {
            stream.remainingNanos();
            AtomicBoolean emittedThisAttempt = new AtomicBoolean();
            Consumer<String> emit = text -> {
                if (text == null || text.isEmpty()) return;
                emittedThisAttempt.set(true);
                textDelta.accept(text);
            };
            try {
                ModelClient.Reply reply = client.streamAttempt(request, emit, stream);
                if (retry >= effective.maxRetries() || !empty(reply)) return reply;
                long delayNanos = effective.backoffNanos(retry);
                log.warn(
                    "empty model stream reply; retrying {}/{} after {}ms",
                    retry + 1,
                    effective.maxRetries(),
                    TimeUnit.NANOSECONDS.toMillis(delayNanos));
                stream.backoff(delayNanos);
            } catch (ModelFailureException failure) {
                stream.checkCancelled();
                if (!failure.code().upstreamRetryable()) {
                    throw failure;
                }
                if (failure.code() == FailureCode.UPSTREAM_TIMEOUT) {
                    if (emittedThisAttempt.get() || retry != 0 || effective.maxRetries() == 0) {
                        throw failure;
                    }
                    // 保留原有的首包超时补偿；已吐正文后超时不再开第二个整轮窗口。
                    ModelStream timeoutRetry = new ModelStream(cancelled, timeout);
                    timeoutRetry.checkCancelled();
                    return client.streamAttempt(request, emit, timeoutRetry);
                }
                if (retry >= effective.maxRetries()) {
                    throw failure;
                }
                long delayNanos = effective.backoffNanos(retry);
                log.warn(
                    "transient model stream failure ({}); retrying {}/{} after {}ms: {}",
                    failure.code(),
                    retry + 1,
                    effective.maxRetries(),
                    TimeUnit.NANOSECONDS.toMillis(delayNanos),
                    rootMessage(failure));
                stream.backoff(delayNanos);
            }
        }
    }

    private static String rootMessage(Throwable failure) {
        Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
        return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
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
