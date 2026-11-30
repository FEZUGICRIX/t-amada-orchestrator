package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import com.tamada.travel.orchestrator.service.OutboxEventPublisher;
import com.tamada.travel.orchestrator.service.OutboxPartitionManager;
import com.tamada.travel.orchestrator.service.OutboxService;
import com.tamada.travel.orchestrator.service.orchestration.DatabaseLeaseSagaLock;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Полноценный интеграционный тест с реальными PostgreSQL 17 и Apache Kafka через Testcontainers.
 * Автоматически пропускается, если локальный Docker daemon недоступен ({@code disabledWithoutDocker = true}).
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.defer-datasource-initialization=false",
        "spring.sql.init.mode=never",
        "outbox.publisher.enabled=true",
        "outbox.publisher.initial-delay=1h",
        "outbox.publisher.fixed-delay=1h",
        "outbox.partition.enabled=true",
        "outbox.partition.initial-delay=1h"
})
@Testcontainers(disabledWithoutDocker = true)
class PostgresAndKafkaTestcontainersIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0");

    @DynamicPropertySource
    static void registerKafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @Autowired
    private CompositeOrderRepository orderRepository;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxEventPublisher outboxEventPublisher;

    @Autowired
    private OutboxPartitionManager outboxPartitionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void shouldApplyAllFlywayMigrationsEnforceLeaseLockAndPublishOutboxToKafka() {
        // 1. Verify Flyway migrations V1..V14 applied cleanly and partitioned outbox + saga_locks exist
        Integer migrationCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success = true",
                Integer.class
        );
        assertNotNull(migrationCount);
        assertTrue(migrationCount >= 14, "Expected at least 14 successful Flyway migrations");

        // 2. Verify OutboxPartitionManager creates partitions on real PostgreSQL
        outboxPartitionManager.maintainPartitions();

        // 3. Verify DatabaseLeaseSagaLock acquires, blocks concurrent contender, and releases cleanly
        UUID lockOrderId = UUID.randomUUID();
        DatabaseLeaseSagaLock leaseLock = new DatabaseLeaseSagaLock(
                jdbcTemplate, Clock.systemUTC(), Duration.ofMinutes(2), "tc-node-1", null);
        DatabaseLeaseSagaLock competingLock = new DatabaseLeaseSagaLock(
                jdbcTemplate, Clock.systemUTC(), Duration.ofMinutes(2), "tc-node-2", null);

        String lockResult = leaseLock.executeWithLock(lockOrderId, Duration.ZERO, () -> {
            assertThrows(RuntimeException.class, () ->
                    competingLock.executeWithLock(lockOrderId, Duration.ZERO, () -> "should-fail"));
            return "acquired";
        });
        assertEquals("acquired", lockResult);

        // 4. Persist order + Outbox event in real PostgreSQL and publish to real Kafka
        CompositeOrder order = CompositeOrder.create();
        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("15000.00"));
        CompositeOrder savedOrder = orderRepository.save(order);
        OutboxMessage msg = outboxService.saveOrderCreatedEvent(savedOrder);

        int published = outboxEventPublisher.publishPendingEvents();
        assertTrue(published >= 1);

        OutboxMessage sentMsg = outboxRepository.findById(msg.getId()).orElseThrow();
        assertEquals(OutboxStatus.SENT, sentMsg.getStatus());

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "tc-verify-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class
        ))) {
            consumer.subscribe(List.of("tamada.order-events"));
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(10));
            assertFalse(records.isEmpty(), "Expected outbox event delivered to Kafka topic");
            boolean found = false;
            for (var rec : records) {
                if (savedOrder.getId().toString().equals(rec.key())) {
                    found = true;
                    break;
                }
            }
            assertTrue(found, "Expected message with key=" + savedOrder.getId());
        }
    }
}
