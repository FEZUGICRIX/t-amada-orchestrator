package com.tamada.travel.orchestrator.config;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OutboxKafkaConfigurationTest {
    @Test
    void shouldBoundBlockingSendWithoutWeakeningProducerReliability() {
        var properties = new OutboxKafkaProperties(true, "events", true, "events.DLQ", 50,
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(5));
        var factory = new OutboxKafkaConfiguration().producerFactory("localhost:9092", properties);
        var configuration = factory.getConfigurationProperties();

        assertEquals(5000L, configuration.get(ProducerConfig.MAX_BLOCK_MS_CONFIG));
        assertEquals("all", configuration.get(ProducerConfig.ACKS_CONFIG));
        assertEquals(true, configuration.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG));
        assertEquals(Integer.MAX_VALUE, configuration.get(ProducerConfig.RETRIES_CONFIG));
    }
}
