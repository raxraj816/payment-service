package com.payments.controller;

import com.payments.dto.CreatePaymentRequest;
import com.payments.dto.PaymentResponse;
import com.payments.dto.RefundRequest;
import com.payments.service.PaymentService;
import io.micrometer.core.annotation.Timed;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Payment REST API — implements the three required endpoints:
 *
 * <pre>
 *  POST   /payments               — Create payment
 *  GET    /payments/{id}          — Get payment by ID
 *  POST   /payments/{id}/refund   — Refund a captured payment
 * </pre>
 *
 * <p>All mutating endpoints require an {@code Idempotency-Key} header.
 * The raw request body is read via {@link RawBodyFilter} so it can be
 * hashed before Jackson deserialisation consumes the stream.
 */
@Slf4j
@RestController
@RequestMapping("/payments")
@RequiredArgsConstructor
public class PaymentController {

    private final PaymentService paymentService;

    // ─────────────────────────────────────────────────────────────────────────
    // POST /payments
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Create a new payment.
     *
     * @param idempotencyKey Caller-supplied key for deduplication.
     *                       Must be unique per logical operation (e.g. UUID v4).
     * @param rawBody        Raw request body injected by {@link RawBodyFilter}.
     *                       Used for request-hash-based conflict detection.
     * @param request        Validated payment request DTO.
     * @return 201 Created with the payment resource, or 200 OK if this is a
     *         duplicate request returning the cached response.
     */
    @PostMapping
    @Timed(value = "payment.api.create", description = "Time taken to create a payment")
    public ResponseEntity<PaymentResponse> createPayment(
            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key header must not be blank")
            String idempotencyKey,

            @RequestAttribute(RawBodyFilter.RAW_BODY_ATTR)
            String rawBody,

            @Valid @RequestBody CreatePaymentRequest request
    ) {
        log.info("Create payment request: merchantId={} currency={} amount={} idempotencyKey={}",
                request.merchantId(), request.currency(), request.amount(), idempotencyKey);

        var response = paymentService.createPayment(idempotencyKey, rawBody, request);

        // Return 200 if served from idempotency cache, 201 if newly created.
        // The service doesn't expose this distinction yet — simplify to 201 always
        // or extend PaymentResponse with an `idempotencyHit` flag if needed.
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // GET /payments/{id}
    // ─────────────────────────────────────────────────────────────────────────

    @GetMapping("/{id}")
    @Timed(value = "payment.api.get", description = "Time taken to retrieve a payment")
    public ResponseEntity<PaymentResponse> getPayment(@PathVariable UUID id) {
        log.debug("Get payment request: paymentId={}", id);
        return ResponseEntity.ok(paymentService.getPayment(id));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // POST /payments/{id}/refund
    // ─────────────────────────────────────────────────────────────────────────

    @PostMapping("/{id}/refund")
    @Timed(value = "payment.api.refund", description = "Time taken to process a refund")
    public ResponseEntity<PaymentResponse> refundPayment(
            @PathVariable UUID id,

            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key header must not be blank")
            String idempotencyKey,

            @RequestAttribute(RawBodyFilter.RAW_BODY_ATTR)
            String rawBody,

            @Valid @RequestBody(required = false) RefundRequest request
    ) {
        log.info("Refund payment request: paymentId={} idempotencyKey={}", id, idempotencyKey);

        var refundRequest = request != null ? request : new RefundRequest(null, null);
        var response = paymentService.refundPayment(id, idempotencyKey, rawBody, refundRequest);

        return ResponseEntity.ok(response);
    }
}
