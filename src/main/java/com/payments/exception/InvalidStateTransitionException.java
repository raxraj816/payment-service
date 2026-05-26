package com.payments.exception;

import com.payments.domain.PaymentStatus;
import java.util.UUID;

public class InvalidStateTransitionException extends NonRetryableException {
    public InvalidStateTransitionException(UUID paymentId, PaymentStatus from, PaymentStatus to) {
        super("Cannot transition payment %s from %s → %s".formatted(paymentId, from, to));
    }
}
