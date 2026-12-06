package com.tamada.travel.orchestrator.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@ConfigurationProperties(prefix = "outbox.publisher")
@Validated
public record OutboxKafkaProperties(
        @DefaultValue("true") boolean enabled,
        @NotBlank @DefaultValue("tamada.order-events") String topic,
        @DefaultValue("true") boolean dlqEnabled,
        @NotBlank @DefaultValue("tamada.order-events.DLQ") String dlqTopic,
        @Min(1) @DefaultValue("50") int batchSize,
        @NotNull @DefaultValue("2s") Duration fixedDelay,
        @NotNull @DefaultValue("1s") Duration initialDelay,
        @NotNull @DefaultValue("5s") Duration sendTimeout,
        @NotNull @DefaultValue("PT2M") Duration lockAtMostFor,
        @NotNull @DefaultValue("PT0S") Duration lockAtLeastFor,
        @Min(1) @DefaultValue("5") int maxRetries,
        @NotNull @DefaultValue("5s") Duration retryInitialDelay,
        @NotNull @DefaultValue("5m") Duration retryMaxDelay
) {
    public OutboxKafkaProperties(
            boolean enabled,
            String topic,
            boolean dlqEnabled,
            String dlqTopic,
            int batchSize,
            Duration fixedDelay,
            Duration initialDelay,
            Duration sendTimeout
    ) {
        this(
                enabled,
                topic,
                dlqEnabled,
                dlqTopic,
                batchSize,
                fixedDelay,
                initialDelay,
                sendTimeout,
                Duration.ofMinutes(2),
                Duration.ZERO,
                5,
                Duration.ofSeconds(5),
                Duration.ofMinutes(5)
        );
    }

    public OutboxKafkaProperties(
            boolean enabled,
            String topic,
            boolean dlqEnabled,
            String dlqTopic,
            int batchSize,
            Duration fixedDelay,
            Duration initialDelay,
            Duration sendTimeout,
            Duration lockAtMostFor,
            Duration lockAtLeastFor
    ) {
        this(
                enabled,
                topic,
                dlqEnabled,
                dlqTopic,
                batchSize,
                fixedDelay,
                initialDelay,
                sendTimeout,
                lockAtMostFor,
                lockAtLeastFor,
                5,
                Duration.ofSeconds(5),
                Duration.ofMinutes(5)
        );
    }

    @ConstructorBinding
    // Direct Java callers can supply raw values before Bean Validation runs.
    @SuppressWarnings("ConstantValue")
    public OutboxKafkaProperties {
        if (topic == null || topic.isBlank()) {
            topic = "tamada.order-events";
        }
        if (dlqTopic == null || dlqTopic.isBlank()) {
            dlqTopic = topic + ".DLQ";
        }
        if (batchSize < 1) {
            batchSize = 50;
        }
        if (fixedDelay == null) {
            fixedDelay = Duration.ofSeconds(2);
        }
        if (initialDelay == null) {
            initialDelay = Duration.ofSeconds(1);
        }
        if (sendTimeout == null) {
            sendTimeout = Duration.ofSeconds(5);
        }
        if (lockAtMostFor == null) {
            lockAtMostFor = Duration.ofMinutes(2);
        }
        if (lockAtLeastFor == null) {
            lockAtLeastFor = Duration.ZERO;
        }
        if (maxRetries < 1) {
            maxRetries = 5;
        }
        if (retryInitialDelay == null) {
            retryInitialDelay = Duration.ofSeconds(5);
        }
        if (retryMaxDelay == null) {
            retryMaxDelay = Duration.ofMinutes(5);
        }
    }

}
