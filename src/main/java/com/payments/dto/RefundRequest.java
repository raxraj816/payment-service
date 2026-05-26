package com.payments.dto;

import jakarta.validation.constraints.*;
import lombok.Builder;

import java.math.BigDecimal;

@Builder
public record RefundRequest(

        /**
         * Optional partial refund amount. If omitted, the full payment amount is refunded.
         */
        @DecimalMin(value = "0.01", message = "refund amount must be greater than 0")
        @Digits(integer = 15, fraction = 4)
        BigDecimal amount,

        @Size(max = 512)
        String reason
) {}
