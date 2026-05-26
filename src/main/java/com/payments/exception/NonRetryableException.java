package com.payments.exception;

import java.util.UUID;

// ─── Retryability marker ──────────────────────────────────────────────────────

/**
 * Thrown for business errors that must NOT be retried
 * (e.g. payment not found, invalid state transition, idempotency conflict).
 */
public class NonRetryableException extends RuntimeException {
    public NonRetryableException(String message) { super(message); }
    public NonRetryableException(String message, Throwable cause) { super(message, cause); }
}
