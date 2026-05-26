package com.payments.exception;

import com.payments.domain.PaymentStatus;

import java.util.UUID;

public class PaymentNotFoundException extends NonRetryableException {
    public PaymentNotFoundException(UUID id) {
        super("Payment not found: " + id);
    }
}
