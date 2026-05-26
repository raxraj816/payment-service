package com.payments.dto;

import jakarta.validation.constraints.*;
import lombok.Builder;

import java.math.BigDecimal;
import java.util.Map;

@Builder
public record CreatePaymentRequest(

        @NotBlank(message = "merchantId is required")
        @Size(max = 64)
        String merchantId,

        @NotBlank(message = "currency is required")
        @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be ISO 4217 (e.g. USD)")
        String currency,

        @NotNull(message = "amount is required")
        @DecimalMin(value = "0.01", message = "amount must be greater than 0")
        @Digits(integer = 15, fraction = 4)
        BigDecimal amount,

        @Size(max = 64)
        String customerId,

        @Size(max = 512)
        String description,

        Map<@Size(max = 64) String, @Size(max = 256) String> metadata
) {}
