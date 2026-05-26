package com.payments.retry;

import com.payments.config.PaymentProperties;
import com.payments.exception.NonRetryableException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Retry executor with full jitter exponential backoff.
 *
 * <p>Algorithm: delay = random(0, min(cap, base * 2^attempt))
 * — "Full Jitter" from AWS Architecture Blog.
 *
 * <p>This avoids retry storms by spreading retries uniformly across
 * the backoff window rather than all retrying at the same time.
 *
 * @see <a href="https://aws.amazon.com/blogs/architecture/exponential-backoff-and-jitter/">
 *      Exponential Backoff And Jitter</a>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetryHandler {

    private final PaymentProperties properties;
    private final MeterRegistry meterRegistry;

    /**
     * Execute {@code operation} with exponential backoff + full jitter retry.
     *
     * @param operationName  label used in logs and metrics
     * @param operation      the callable to attempt
     * @param <T>            return type
     * @return result of the operation
     * @throws NonRetryableException if the operation throws one (propagated immediately)
     * @throws RuntimeException      after max retries are exhausted
     */
    public <T> T executeWithRetry(String operationName, Supplier<T> operation) {
        var cfg = properties.getRetry();
        int maxAttempts = cfg.getMaxAttempts();
        long baseDelay  = cfg.getInitialDelayMs();
        long maxDelay   = cfg.getMaxDelayMs();
        double multiplier = cfg.getMultiplier();

        Exception lastException = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                T result = operation.get();
                if (attempt > 1) {
                    log.info("Retry succeeded: operation={} attempt={}", operationName, attempt);
                    meterRegistry.counter("payment.retry.success",
                            Tags.of("operation", operationName, "attempt", String.valueOf(attempt))).increment();
                }
                return result;

            } catch (NonRetryableException e) {
                log.warn("Non-retryable failure: operation={} error={}", operationName, e.getMessage());
                meterRegistry.counter("payment.retry.non_retryable",
                        Tags.of("operation", operationName)).increment();
                throw e;

            } catch (Exception e) {
                lastException = e;
                meterRegistry.counter("payment.retry.attempt",
                        Tags.of("operation", operationName, "attempt", String.valueOf(attempt))).increment();

                if (attempt == maxAttempts) {
                    log.error("All retries exhausted: operation={} attempts={} error={}",
                            operationName, maxAttempts, e.getMessage(), e);
                    break;
                }

                long delay = computeBackoffDelay(attempt, baseDelay, maxDelay, multiplier);
                log.warn("Transient failure, retrying: operation={} attempt={}/{} delayMs={} error={}",
                        operationName, attempt, maxAttempts, delay, e.getMessage());

                sleep(delay);
            }
        }

        meterRegistry.counter("payment.retry.exhausted",
                Tags.of("operation", operationName)).increment();
        throw new RuntimeException(
                "Operation '%s' failed after %d attempts".formatted(operationName, maxAttempts),
                lastException);
    }

    /**
     * Full jitter: delay = random_between(0, min(cap, base * multiplier^(attempt-1)))
     */
    private long computeBackoffDelay(int attempt, long baseDelayMs, long maxDelayMs, double multiplier) {
        // Exponential ceiling
        double ceiling = Math.min(maxDelayMs, baseDelayMs * Math.pow(multiplier, attempt - 1));
        // Full jitter — uniform random in [0, ceiling]
        return (long) (ThreadLocalRandom.current().nextDouble() * ceiling);
    }

    private void sleep(long millis) {
        if (millis <= 0) return;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Retry sleep interrupted", ie);
        }
    }
}
