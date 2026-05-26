package com.payments.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payments.domain.Payment;
import com.payments.domain.PaymentStatus;
import com.payments.dto.CreatePaymentRequest;
import com.payments.dto.PaymentResponse;
import com.payments.dto.RefundRequest;
import com.payments.exception.InvalidStateTransitionException;
import com.payments.exception.PaymentNotFoundException;
import com.payments.observability.MdcFilter;
import com.payments.observability.PaymentMetrics;
import com.payments.repository.PaymentRepository;
import com.payments.retry.RetryHandler;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentRepository     paymentRepository;
    private final IdempotencyService    idempotencyService;
    private final KafkaPublisher        kafkaPublisher;
    private final PaymentMetrics        metrics;
    private final RetryHandler          retryHandler;
    private final ObjectMapper          objectMapper;

    // ── Create ────────────────────────────────────────────────────────────────

    /**
     * Create a new payment.
     *
     * <p>Idempotency guarantee: duplicate requests with the same Idempotency-Key
     * and identical body are detected before any processing and the original
     * response is returned verbatim.
     *
     * @param idempotencyKey unique caller-supplied key (from Idempotency-Key header)
     * @param rawBody        raw JSON request body (used for hash-based dedup)
     * @param request        parsed and validated request DTO
     * @return payment response (new or cached)
     */
    @Transactional
    public PaymentResponse createPayment(
            String idempotencyKey,
            String rawBody,
            CreatePaymentRequest request
    ) {
        var requestHash = idempotencyService.hashRequestBody(rawBody);

        // ── 1. Idempotency check (completed records only) ─────────────────────
        var existing = idempotencyService.findExistingRecord(idempotencyKey, requestHash);
        if (existing.isPresent()) {
            log.info("Returning cached response for idempotency key: key={}", idempotencyKey);
            metrics.incrementIdempotencyHit();
            return deserializeResponse(existing.get().getResponseBody());
        }

        // ── 2. Claim idempotency key (serializes via PK unique constraint) ────
        var claimed = idempotencyService.claimOrGet(idempotencyKey, requestHash);
        if (claimed.isPresent()) {
            var record = claimed.get();
            idempotencyService.validateRequestHash(idempotencyKey, requestHash, record.getRequestHash());
            if (isCompleted(record)) {
                log.info("Concurrent request cached response: key={}", idempotencyKey);
                metrics.incrementIdempotencyHit();
                return deserializeResponse(record.getResponseBody());
            }
            // Another request claimed this key but hasn't completed — client should retry
            log.warn("Concurrent request still processing: key={}", idempotencyKey);
            throw new RuntimeException("Request with idempotency key '" + idempotencyKey + "' is still being processed");
        }

        Timer.Sample timerSample = metrics.startTimer();
        boolean success = false;

        try {
            // ── 3. Build and persist the payment ─────────────────────────────
            var payment = retryHandler.executeWithRetry("create-payment", () -> {
                var p = Payment.builder()
                        .externalId(UUID.randomUUID().toString())
                        .status(PaymentStatus.CREATED)
                        .amount(request.amount())
                        .currency(request.currency())
                        .merchantId(request.merchantId())
                        .customerId(request.customerId())
                        .description(request.description())
                        .metadata(request.metadata())
                        .build();
                return paymentRepository.save(p);
            });

            MdcFilter.setPaymentId(payment.getId().toString());
            log.info("Payment created: paymentId={} externalId={} amount={} currency={}",
                    payment.getId(), payment.getExternalId(),
                    payment.getAmount(), payment.getCurrency());

            // ── 4. Authorize with failure handling ────────────────────────────
            PaymentResponse response;
            try {
                authorizePayment(payment);
                response = PaymentResponse.from(payment);

                kafkaPublisher.publishCreated(payment);
                kafkaPublisher.publishAuthorized(payment);

                metrics.incrementCreated();
                success = true;

            } catch (Exception e) {
                log.error("Payment authorization failed: paymentId={}", payment.getId(), e);
                payment.fail("Authorization failed: " + e.getMessage());
                paymentRepository.save(payment);

                response = PaymentResponse.from(payment);
                kafkaPublisher.publishFailed(payment);
                metrics.incrementState("FAILED");
            }

            // ── 5. Complete idempotency record ────────────────────────────────
            idempotencyService.complete(idempotencyKey, requestHash, response, 201, payment.getId());

            return response;

        } finally {
            metrics.stopTimer(timerSample, success);
        }
    }

    // ── Get ───────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PaymentResponse getPayment(UUID paymentId) {
        var payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        MdcFilter.setPaymentId(paymentId.toString());
        log.debug("Payment retrieved: paymentId={} status={}", paymentId, payment.getStatus());

        return PaymentResponse.from(payment);
    }

    // ── Refund ────────────────────────────────────────────────────────────────

    /**
     * Refund a captured payment.
     *
     * <p>Uses a pessimistic DB lock to prevent concurrent refund/state-change races.
     * Retries on transient failures (connection timeouts, lock waits) but not on
     * business rule violations.
     */
    @Transactional
    public PaymentResponse refundPayment(
            UUID paymentId,
            String idempotencyKey,
            String rawBody,
            RefundRequest request
    ) {
        var requestHash = idempotencyService.hashRequestBody(rawBody);

        // ── 1. Idempotency check (completed records only) ─────────────────────
        var existing = idempotencyService.findExistingRecord(idempotencyKey, requestHash);
        if (existing.isPresent()) {
            log.info("Returning cached refund response: key={}", idempotencyKey);
            metrics.incrementIdempotencyHit();
            return deserializeResponse(existing.get().getResponseBody());
        }

        // ── 2. Claim idempotency key (serializes concurrent access) ───────────
        var claimed = idempotencyService.claimOrGet(idempotencyKey, requestHash);
        if (claimed.isPresent()) {
            var record = claimed.get();
            idempotencyService.validateRequestHash(idempotencyKey, requestHash, record.getRequestHash());
            if (isCompleted(record)) {
                log.info("Concurrent refund cached response: key={}", idempotencyKey);
                metrics.incrementIdempotencyHit();
                return deserializeResponse(record.getResponseBody());
            }
            log.warn("Concurrent refund still processing: key={}", idempotencyKey);
            throw new RuntimeException("Refund with idempotency key '" + idempotencyKey + "' is still being processed");
        }

        // ── 3. Load with pessimistic lock ─────────────────────────────────────
        var payment = retryHandler.executeWithRetry("refund-load", () ->
                paymentRepository.findByIdForUpdate(paymentId)
                        .orElseThrow(() -> new PaymentNotFoundException(paymentId))
        );

        MdcFilter.setPaymentId(paymentId.toString());

        // ── 4. Validate state transition ──────────────────────────────────────
        if (!payment.getStatus().canTransitionTo(PaymentStatus.REFUNDED)) {
            throw new InvalidStateTransitionException(paymentId, payment.getStatus(), PaymentStatus.REFUNDED);
        }

        // ── 5. Process refund (replace with real gateway call) ────────────────
        retryHandler.executeWithRetry("refund-gateway", () -> {
            simulateGatewayRefund(payment, request);
            return null;
        });

        payment.refund();
        paymentRepository.save(payment);

        log.info("Payment refunded: paymentId={} amount={}", paymentId,
                request.amount() != null ? request.amount() : payment.getAmount());

        var response = PaymentResponse.from(payment);

        // ── 6. Complete idempotency record & publish event ────────────────────
        idempotencyService.complete(idempotencyKey, requestHash, response, 200, paymentId);
        kafkaPublisher.publishRefunded(payment);
        metrics.incrementRefund();
        metrics.incrementState("REFUNDED");

        return response;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Simulates gateway authorization. Replace with actual payment processor SDK call.
     * Wrapped in retry logic by the caller or internally for transient errors.
     */
    private void authorizePayment(Payment payment) {
        retryHandler.executeWithRetry("authorize-gateway", () -> {
            // TODO: call actual payment gateway (Stripe, Adyen, etc.)
            // Simulate authorization — in production, call gateway and handle:
            //   - Network timeouts → retryable
            //   - Insufficient funds → non-retryable (fail the payment)
            //   - Invalid card → non-retryable
            log.debug("Authorizing payment with gateway: paymentId={}", payment.getId());

            payment.authorize();
            // Immediately capture after authorization (adjust for auth-only flows)
            payment.capture();
            paymentRepository.save(payment);

            metrics.incrementState("AUTHORIZED");
            metrics.incrementState("CAPTURED");
            kafkaPublisher.publishCaptured(payment);

            return null;
        });
    }

    private void simulateGatewayRefund(Payment payment, RefundRequest request) {
        // TODO: call actual refund API
        log.debug("Calling gateway refund: paymentId={} amount={}", payment.getId(), request.amount());
    }

    private PaymentResponse deserializeResponse(String json) {
        try {
            return objectMapper.readValue(json, PaymentResponse.class);
        } catch (Exception e) {
            throw new RuntimeException("Failed to deserialise cached idempotency response", e);
        }
    }

    private static boolean isCompleted(com.payments.domain.IdempotencyRecord record) {
        return record.getHttpStatus() > 0
                && record.getResponseBody() != null
                && !record.getResponseBody().isEmpty();
    }
}
