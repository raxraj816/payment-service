package com.payments.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payments.event.PaymentEvent;
import com.payments.repository.OutboxRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxRelay {

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, PaymentEvent> kafkaTemplate;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    @Scheduled(fixedDelayString = "${payment.outbox.poll-interval-ms:2000}")
    @Transactional
    public void publishPendingEvents() {
        var pending = outboxRepository.findByPublishedAtIsNullOrderByCreatedAtAsc(PageRequest.of(0, 100));

        if (pending.isEmpty()) {
            return;
        }

        log.debug("Outbox relay: publishing {} pending events", pending.size());

        for (var record : pending) {
            try {
                var event = objectMapper.readValue(record.getPayload(), PaymentEvent.class);

                var future = kafkaTemplate.send(
                        record.getEventType(),
                        event.paymentId().toString(),
                        event
                );

                future.get(10, TimeUnit.SECONDS);

                record.markPublished();
                outboxRepository.save(record);

                meterRegistry.counter("payment.outbox.published",
                        Tags.of("eventType", record.getEventType())).increment();

                log.debug("Outbox event published: topic={} paymentId={} offset={}",
                        record.getEventType(), event.paymentId());

            } catch (Exception e) {
                log.error("Failed to publish outbox event: id={} type={} error={}",
                        record.getId(), record.getEventType(), e.getMessage());

                record.incrementRetry(e.getMessage());
                outboxRepository.save(record);

                meterRegistry.counter("payment.outbox.failed",
                        Tags.of("eventType", record.getEventType())).increment();
            }
        }
    }
}
