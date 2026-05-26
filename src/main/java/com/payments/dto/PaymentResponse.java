package com.payments.dto;

import com.payments.domain.Payment;
import com.payments.domain.PaymentStatus;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Builder
public record PaymentResponse(
        UUID id,
        String externalId,
        PaymentStatus status,
        BigDecimal amount,
        String currency,
        String merchantId,
        String customerId,
        String description,
        Map<String, String> metadata,
        String failureReason,
        Instant createdAt,
        Instant updatedAt,
        Instant authorizedAt,
        Instant capturedAt,
        Instant failedAt,
        Instant refundedAt
) {
    public static PaymentResponse from(Payment p) {
        return PaymentResponse.builder()
                .id(p.getId())
                .externalId(p.getExternalId())
                .status(p.getStatus())
                .amount(p.getAmount())
                .currency(p.getCurrency())
                .merchantId(p.getMerchantId())
                .customerId(p.getCustomerId())
                .description(p.getDescription())
                .metadata(p.getMetadata())
                .failureReason(p.getFailureReason())
                .createdAt(p.getCreatedAt())
                .updatedAt(p.getUpdatedAt())
                .authorizedAt(p.getAuthorizedAt())
                .capturedAt(p.getCapturedAt())
                .failedAt(p.getFailedAt())
                .refundedAt(p.getRefundedAt())
                .build();
    }
}
