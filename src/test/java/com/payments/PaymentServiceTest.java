package com.payments;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.payments.config.PaymentProperties;
import com.payments.domain.Payment;
import com.payments.domain.PaymentStatus;
import com.payments.dto.CreatePaymentRequest;
import com.payments.dto.PaymentResponse;
import com.payments.dto.RefundRequest;
import com.payments.exception.IdempotencyConflictException;
import com.payments.exception.InvalidStateTransitionException;
import com.payments.exception.PaymentNotFoundException;
import com.payments.observability.PaymentMetrics;
import com.payments.repository.PaymentRepository;
import com.payments.retry.RetryHandler;
import com.payments.service.IdempotencyService;
import com.payments.service.KafkaPublisher;
import com.payments.service.PaymentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentService")
class PaymentServiceTest {

    @Mock PaymentRepository     paymentRepository;
    @Mock IdempotencyService    idempotencyService;
    @Mock KafkaPublisher        kafkaPublisher;
    @Mock PaymentMetrics        metrics;

    private PaymentService sut;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

        var props = new PaymentProperties();
        var registry = new SimpleMeterRegistry();
        var retryHandler = new RetryHandler(props, registry);

        sut = new PaymentService(paymentRepository, idempotencyService,
                kafkaPublisher, metrics, retryHandler, objectMapper);
    }

    // ── Create ────────────────────────────────────────────────────────────────

    @Nested @DisplayName("createPayment")
    class CreatePayment {

        private static final String KEY  = "idem-key-001";
        private static final String BODY = """
                {"merchantId":"mer1","currency":"USD","amount":99.99}""";

        @Test
        @DisplayName("returns cached response on duplicate idempotency key")
        void duplicateIdempotencyKey_returnsCached() throws Exception {
            var cachedResponse = PaymentResponse.builder()
                    .id(UUID.randomUUID())
                    .status(PaymentStatus.CAPTURED)
                    .amount(new BigDecimal("99.99"))
                    .currency("USD")
                    .merchantId("mer1")
                    .build();

            var record = com.payments.domain.IdempotencyRecord.builder()
                    .idempotencyKey(KEY)
                    .requestHash("hash")
                    .responseBody(objectMapper.writeValueAsString(cachedResponse))
                    .httpStatus(201)
                    .build();

            when(idempotencyService.hashRequestBody(BODY)).thenReturn("hash");
            when(idempotencyService.findExistingRecord(KEY, "hash")).thenReturn(Optional.of(record));

            var request = new CreatePaymentRequest("mer1", "USD", new BigDecimal("99.99"), null, null, null);
            var result  = sut.createPayment(KEY, BODY, request);

            assertThat(result.status()).isEqualTo(PaymentStatus.CAPTURED);
            verify(paymentRepository, never()).save(any());
            verify(kafkaPublisher, never()).publishCreated(any());
            verify(metrics).incrementIdempotencyHit();
        }

        @Test
        @DisplayName("saves payment and publishes events on first request")
        void newRequest_savesAndPublishes() {
            when(idempotencyService.hashRequestBody(any())).thenReturn("hash");
            when(idempotencyService.findExistingRecord(any(), any())).thenReturn(Optional.empty());
            when(paymentRepository.save(any())).thenAnswer(invocation -> {
                var payment = invocation.getArgument(0, Payment.class);
                if (payment.getId() == null) {
                    payment.setId(UUID.randomUUID());
                }
                return payment;
            });

            var request = new CreatePaymentRequest("mer1", "USD", new BigDecimal("50.00"), null, null, null);
            var result  = sut.createPayment(KEY, BODY, request);

            assertThat(result.merchantId()).isEqualTo("mer1");
            verify(paymentRepository, atLeastOnce()).save(any());
            verify(idempotencyService).complete(eq(KEY), eq("hash"), any(), eq(201), any());
            verify(kafkaPublisher).publishCreated(any());
        }

        @Test
        @DisplayName("throws IdempotencyConflictException on body mismatch")
        void bodyMismatch_throwsConflict() {
            when(idempotencyService.hashRequestBody(any())).thenReturn("hash-new");
            when(idempotencyService.findExistingRecord(any(), any()))
                    .thenThrow(new IdempotencyConflictException(KEY));

            var request = new CreatePaymentRequest("mer1", "USD", new BigDecimal("1.00"), null, null, null);

            assertThatThrownBy(() -> sut.createPayment(KEY, BODY, request))
                    .isInstanceOf(IdempotencyConflictException.class);
        }
    }

    // ── Get ───────────────────────────────────────────────────────────────────

    @Nested @DisplayName("getPayment")
    class GetPayment {

        @Test
        @DisplayName("returns payment when found")
        void found_returnsResponse() {
            var payment = buildPayment(PaymentStatus.CAPTURED);
            when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));

            var result = sut.getPayment(payment.getId());

            assertThat(result.id()).isEqualTo(payment.getId());
            assertThat(result.status()).isEqualTo(PaymentStatus.CAPTURED);
        }

        @Test
        @DisplayName("throws PaymentNotFoundException when not found")
        void notFound_throws() {
            var id = UUID.randomUUID();
            when(paymentRepository.findById(id)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> sut.getPayment(id))
                    .isInstanceOf(PaymentNotFoundException.class)
                    .hasMessageContaining(id.toString());
        }
    }

    // ── Refund ────────────────────────────────────────────────────────────────

    @Nested @DisplayName("refundPayment")
    class RefundPayment {

        private static final String REFUND_KEY  = "refund-idem-001";
        private static final String REFUND_BODY = "{}";

        @Test
        @DisplayName("successfully refunds a CAPTURED payment")
        void captured_refundsSuccessfully() {
            var payment = buildPayment(PaymentStatus.CAPTURED);

            when(idempotencyService.hashRequestBody(REFUND_BODY)).thenReturn("rhash");
            when(idempotencyService.findExistingRecord(REFUND_KEY, "rhash")).thenReturn(Optional.empty());
            when(paymentRepository.findByIdForUpdate(payment.getId())).thenReturn(Optional.of(payment));
            when(paymentRepository.save(any())).thenReturn(payment);

            var result = sut.refundPayment(payment.getId(), REFUND_KEY, REFUND_BODY, new RefundRequest(null, null));

            assertThat(result.status()).isEqualTo(PaymentStatus.REFUNDED);
            verify(kafkaPublisher).publishRefunded(any());
            verify(metrics).incrementRefund();
        }

        @Test
        @DisplayName("throws InvalidStateTransitionException when payment is FAILED")
        void failed_throwsInvalidTransition() {
            var payment = buildPayment(PaymentStatus.FAILED);

            when(idempotencyService.hashRequestBody(REFUND_BODY)).thenReturn("rhash");
            when(idempotencyService.findExistingRecord(REFUND_KEY, "rhash")).thenReturn(Optional.empty());
            when(paymentRepository.findByIdForUpdate(payment.getId())).thenReturn(Optional.of(payment));

            assertThatThrownBy(() ->
                    sut.refundPayment(payment.getId(), REFUND_KEY, REFUND_BODY, new RefundRequest(null, null))
            ).isInstanceOf(InvalidStateTransitionException.class);
        }
    }

    // ── State Machine ─────────────────────────────────────────────────────────

    @Nested @DisplayName("PaymentStatus state machine")
    class StateMachineTests {

        @Test @DisplayName("CREATED can transition to AUTHORIZED and FAILED")
        void created_validTransitions() {
            assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.AUTHORIZED)).isTrue();
            assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.FAILED)).isTrue();
            assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.CAPTURED)).isFalse();
            assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.REFUNDED)).isFalse();
        }

        @Test @DisplayName("CAPTURED can only transition to REFUNDED")
        void captured_validTransitions() {
            assertThat(PaymentStatus.CAPTURED.canTransitionTo(PaymentStatus.REFUNDED)).isTrue();
            assertThat(PaymentStatus.CAPTURED.canTransitionTo(PaymentStatus.FAILED)).isFalse();
        }

        @Test @DisplayName("FAILED and REFUNDED are terminal states")
        void terminalStates() {
            assertThat(PaymentStatus.FAILED.isTerminal()).isTrue();
            assertThat(PaymentStatus.REFUNDED.isTerminal()).isTrue();
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Payment buildPayment(PaymentStatus status) {
        return Payment.builder()
                .id(UUID.randomUUID())
                .externalId(UUID.randomUUID().toString())
                .status(status)
                .amount(new BigDecimal("99.99"))
                .currency("USD")
                .merchantId("mer1")
                .version(0L)
                .build();
    }
}
