package com.payments.config;

import com.payments.event.PaymentEvent;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    // ── Producer ──────────────────────────────────────────────────────────────

    @Bean
    public ProducerFactory<String, PaymentEvent> paymentEventProducerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        // Idempotent producer: exactly-once delivery at the broker level
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        // Batching / throughput
        props.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, 16384);
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "snappy");
        props.put(JsonSerializer.ADD_TYPE_INFO_HEADERS, false);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, PaymentEvent> kafkaTemplate() {
        return new KafkaTemplate<>(paymentEventProducerFactory());
    }

    // ── Topic definitions ─────────────────────────────────────────────────────

    @Bean public NewTopic paymentCreatedTopic() {
        return TopicBuilder.name("payment.created").partitions(6).replicas(1).build();
    }

    @Bean public NewTopic paymentAuthorizedTopic() {
        return TopicBuilder.name("payment.authorized").partitions(6).replicas(1).build();
    }

    @Bean public NewTopic paymentCapturedTopic() {
        return TopicBuilder.name("payment.captured").partitions(6).replicas(1).build();
    }

    @Bean public NewTopic paymentFailedTopic() {
        return TopicBuilder.name("payment.failed").partitions(6).replicas(1).build();
    }

    @Bean public NewTopic paymentRefundedTopic() {
        return TopicBuilder.name("payment.refunded").partitions(6).replicas(1).build();
    }

    /** Dead-letter topic for events that could not be delivered after all retries. */
    @Bean public NewTopic paymentDltTopic() {
        return TopicBuilder.name("payment.events.DLT").partitions(1).replicas(1).build();
    }
}
