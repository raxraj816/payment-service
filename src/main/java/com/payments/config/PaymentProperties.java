package com.payments.config;

import jakarta.validation.constraints.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties(prefix = "payment")
@Validated
@Getter
@Setter
public class PaymentProperties {

    private Idempotency idempotency = new Idempotency();
    private Retry retry = new Retry();
    private Kafka kafka = new Kafka();

    @Getter @Setter
    public static class Idempotency {
        @Min(1) @Max(168)
        private int ttlHours = 24;
    }

    @Getter @Setter
    public static class Retry {
        @Min(1) @Max(10)
        private int maxAttempts = 3;

        @Min(10)
        private long initialDelayMs = 100;

        @Min(100)
        private long maxDelayMs = 2000;

        @DecimalMin("1.0")
        private double multiplier = 2.0;

        @DecimalMin("0.0") @DecimalMax("1.0")
        private double jitterFactor = 0.3;
    }

    @Getter @Setter
    public static class Kafka {
        private Topics topics = new Topics();

        @Getter @Setter
        public static class Topics {
            private String paymentCreated   = "payment.created";
            private String paymentAuthorized = "payment.authorized";
            private String paymentCaptured  = "payment.captured";
            private String paymentFailed    = "payment.failed";
            private String paymentRefunded  = "payment.refunded";
        }
    }
}
