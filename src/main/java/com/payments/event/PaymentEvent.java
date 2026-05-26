package com.payments.event;

import com.payments.domain.Payment;
import com.payments.domain.PaymentStatus;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Canonical event envelope published to Kafka for every payment state change.
 *
 * <p>Schema is intentionally flat (no nested objects) to maximise consumer
 * compatibility and avoid schema evolution pitfalls.
 */
@Builder
public record PaymentEvent(
        /** Globally unique event identifier for deduplication by consumers. */
        UUID eventId,

        /** The Kafka topic this event targets. */
        String eventType,

        UUID paymentId,
        String externalId,
        PaymentStatus status,
        BigDecimal amount,
        String currency,
        String merchantId,
        String customerId,
        String failureReason,
        Instant occurredAt
) {
    public static PaymentEvent from(Payment payment, String eventType) {
        return PaymentEvent.builder()
                .eventId(UUID.randomUUID())
                .eventType(eventType)
                .paymentId(payment.getId())
                .externalId(payment.getExternalId())
                .status(payment.getStatus())
                .amount(payment.getAmount())
                .currency(payment.getCurrency())
                .merchantId(payment.getMerchantId())
                .customerId(payment.getCustomerId())
                .failureReason(payment.getFailureReason())
                .occurredAt(Instant.now())
                .build();
    }
}
