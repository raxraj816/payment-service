package com.payments.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payments.config.PaymentProperties;
import com.payments.domain.OutboxRecord;
import com.payments.domain.Payment;
import com.payments.event.PaymentEvent;
import com.payments.repository.OutboxRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class KafkaPublisher {

    private final OutboxRepository outboxRepository;
    private final PaymentProperties properties;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    public void publishCreated(Payment payment) {
        publish(payment, properties.getKafka().getTopics().getPaymentCreated());
    }

    public void publishAuthorized(Payment payment) {
        publish(payment, properties.getKafka().getTopics().getPaymentAuthorized());
    }

    public void publishCaptured(Payment payment) {
        publish(payment, properties.getKafka().getTopics().getPaymentCaptured());
    }

    public void publishFailed(Payment payment) {
        publish(payment, properties.getKafka().getTopics().getPaymentFailed());
    }

    public void publishRefunded(Payment payment) {
        publish(payment, properties.getKafka().getTopics().getPaymentRefunded());
    }

    private void publish(Payment payment, String topic) {
        var event = PaymentEvent.from(payment, topic);
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize payment event: topic={} paymentId={}", topic, payment.getId(), e);
            meterRegistry.counter("payment.outbox.serialize_error",
                    Tags.of("topic", topic)).increment();
            return;
        }

        var record = OutboxRecord.builder()
                .paymentId(payment.getId())
                .eventType(topic)
                .payload(payloadJson)
                .build();

        outboxRepository.save(record);
        meterRegistry.counter("payment.outbox.enqueued",
                Tags.of("topic", topic)).increment();

        log.debug("Outbox record enqueued: topic={} paymentId={} recordId={}",
                topic, payment.getId(), record.getId());
    }
}
