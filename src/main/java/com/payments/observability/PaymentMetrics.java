package com.payments.observability;

import com.payments.domain.PaymentStatus;
import com.payments.repository.PaymentRepository;
import io.micrometer.core.instrument.*;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registers all custom payment metrics with Micrometer.
 *
 * <p>Metrics exposed:
 * <ul>
 *   <li>{@code payment.created.total}           — counter, payments created</li>
 *   <li>{@code payment.state.total}             — counter per status</li>
 *   <li>{@code payment.processing.duration}     — timer for full create→capture path</li>
 *   <li>{@code payment.active.gauge}            — gauge of in-flight payments</li>
 *   <li>{@code payment.idempotency.hit.total}   — idempotency cache hits</li>
 *   <li>{@code payment.refund.total}            — refund counter</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentMetrics {

    private final MeterRegistry registry;
    private final PaymentRepository paymentRepository;

    private Counter paymentCreatedCounter;
    private Counter refundCounter;
    private Counter idempotencyHitCounter;
    private Timer processingTimer;

    @PostConstruct
    void init() {
        paymentCreatedCounter = Counter.builder("payment.created.total")
                .description("Total number of payments created")
                .register(registry);

        refundCounter = Counter.builder("payment.refund.total")
                .description("Total number of refunds processed")
                .register(registry);

        idempotencyHitCounter = Counter.builder("payment.idempotency.hit.total")
                .description("Number of duplicate requests served from idempotency cache")
                .register(registry);

        processingTimer = Timer.builder("payment.processing.duration")
                .description("End-to-end payment processing latency")
                .publishPercentiles(0.5, 0.95, 0.99)
                .publishPercentileHistogram()
                .sla(Duration.ofMillis(200), Duration.ofMillis(500), Duration.ofSeconds(1))
                .register(registry);

        // Live gauge — queries DB so keep the refresh interval in mind
        Gauge.builder("payment.active.gauge", paymentRepository,
                        repo -> repo.countByStatus(PaymentStatus.AUTHORIZED) +
                                repo.countByStatus(PaymentStatus.CREATED))
                .description("Number of payments currently in-flight (CREATED + AUTHORIZED)")
                .register(registry);
    }

    public void incrementCreated() {
        paymentCreatedCounter.increment();
        incrementState("CREATED");
    }

    public void incrementState(String status) {
        Counter.builder("payment.state.total")
                .tag("status", status)
                .description("Payments transitioned to each state")
                .register(registry)
                .increment();
    }

    public void incrementRefund() {
        refundCounter.increment();
    }

    public void incrementIdempotencyHit() {
        idempotencyHitCounter.increment();
    }

    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    public void stopTimer(Timer.Sample sample, boolean success) {
        sample.stop(Timer.builder("payment.processing.duration")
                .tag("outcome", success ? "success" : "failure")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry));
    }
}
