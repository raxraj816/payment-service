package com.payments.exception;

/**
 * Raised when the same Idempotency-Key is reused with a different request body.
 * Per spec this should be an HTTP 422 / 409 — never silently reprocess.
 */
public class IdempotencyConflictException extends NonRetryableException {
    public IdempotencyConflictException(String idempotencyKey) {
        super("Idempotency-Key '%s' was already used with a different request body".formatted(idempotencyKey));
    }
}
