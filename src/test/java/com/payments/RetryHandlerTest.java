package com.payments;

import com.payments.config.PaymentProperties;
import com.payments.exception.NonRetryableException;
import com.payments.retry.RetryHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

@DisplayName("RetryHandler")
class RetryHandlerTest {

    private RetryHandler retryHandler;

    @BeforeEach
    void setUp() {
        var props = new PaymentProperties();
        props.getRetry().setMaxAttempts(3);
        props.getRetry().setInitialDelayMs(1);   // Fast for tests
        props.getRetry().setMaxDelayMs(10);
        props.getRetry().setMultiplier(2.0);

        retryHandler = new RetryHandler(props, new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("succeeds on first attempt without retrying")
    void successOnFirstAttempt() {
        var counter = new AtomicInteger(0);
        var result = retryHandler.executeWithRetry("test", () -> {
            counter.incrementAndGet();
            return "ok";
        });
        assertThat(result).isEqualTo("ok");
        assertThat(counter.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("retries transient failure and succeeds on second attempt")
    void retriesAndSucceeds() {
        var counter = new AtomicInteger(0);
        var result = retryHandler.executeWithRetry("test", () -> {
            if (counter.incrementAndGet() < 2) {
                throw new RuntimeException("transient");
            }
            return "recovered";
        });
        assertThat(result).isEqualTo("recovered");
        assertThat(counter.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("exhausts retries and throws after max attempts")
    void exhaustsRetries() {
        var counter = new AtomicInteger(0);
        assertThatThrownBy(() ->
                retryHandler.executeWithRetry("test", () -> {
                    counter.incrementAndGet();
                    throw new RuntimeException("always fails");
                })
        ).isInstanceOf(RuntimeException.class)
         .hasMessageContaining("failed after 3 attempts");

        assertThat(counter.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("does not retry NonRetryableException")
    void doesNotRetryNonRetryable() {
        var counter = new AtomicInteger(0);
        assertThatThrownBy(() ->
                retryHandler.executeWithRetry("test", () -> {
                    counter.incrementAndGet();
                    throw new NonRetryableException("business rule violation");
                })
        ).isInstanceOf(NonRetryableException.class);

        assertThat(counter.get()).isEqualTo(1);
    }
}
