package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import com.tamada.travel.orchestrator.service.OutboxEventPublisher;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.support.StorageBasedLockProvider;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "outbox.publisher.enabled=true",
        "outbox.publisher.initial-delay=1h",
        "outbox.publisher.fixed-delay=1h",
        "outbox.publisher.lock-at-most-for=PT2M",
        "outbox.publisher.lock-at-least-for=PT0S"
})
class OutboxShedLockIntegrationTest {

    private static final String LOCK_NAME = "outboxPublishingLock";

    @Autowired
    private OutboxEventPublisher outboxEventPublisher;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private LockProvider lockProvider;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private KafkaTemplate<String, String> kafkaTemplate;

    @BeforeEach
    void setUp() {
        cleanState();
        reset(kafkaTemplate);
    }

    @AfterEach
    void tearDown() {
        cleanState();
    }

    private void cleanState() {
        outboxRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM shedlock WHERE name = ?", LOCK_NAME);
        if (lockProvider instanceof StorageBasedLockProvider storageLockProvider) {
            storageLockProvider.clearCache();
        }
    }

    @Test
    void shouldRegisterJdbcTemplateLockProviderBean() {
        assertInstanceOf(JdbcTemplateLockProvider.class, lockProvider);
    }

    @Test
    void shouldAcquireShedLockPublishPendingEventsAndReleaseLock() {
        OutboxMessage message = outboxRepository.save(
                new OutboxMessage("COMPOSITE_ORDER", UUID.randomUUID().toString(), "ORDER_CREATED", "{}")
        );

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenAnswer(invocation -> {
                    ProducerRecord<String, String> record = invocation.getArgument(0);
                    return completedSendFuture(record.topic(), record.key(), record.value());
                });

        outboxEventPublisher.scheduledPublish();

        OutboxMessage reloaded = outboxRepository.findById(message.getId()).orElseThrow();
        assertEquals(OutboxStatus.SENT, reloaded.getStatus());
        assertNotNull(reloaded.getProcessedAt());
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));

        Integer lockRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM shedlock WHERE name = ?",
                Integer.class,
                LOCK_NAME
        );
        assertEquals(1, lockRows);

        // Замок должен быть освобождён после завершения scheduledPublish (lock_until <= CURRENT_TIMESTAMP)
        Optional<SimpleLock> nextLock = lockProvider.lock(
                new LockConfiguration(Instant.now(), LOCK_NAME, Duration.ofSeconds(10), Duration.ZERO)
        );
        assertTrue(nextLock.isPresent(), "Lock should be released immediately after scheduledPublish completes");
        nextLock.get().unlock();
    }

    @Test
    void shouldSkipPublishingWhenAnotherReplicaHoldsOutboxPublishingLock() {
        OutboxMessage message = outboxRepository.save(
                new OutboxMessage("COMPOSITE_ORDER", UUID.randomUUID().toString(), "ORDER_CREATED", "{}")
        );

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenAnswer(invocation -> {
                    ProducerRecord<String, String> record = invocation.getArgument(0);
                    return completedSendFuture(record.topic(), record.key(), record.value());
                });

        Optional<SimpleLock> remoteReplicaLock = lockProvider.lock(
                new LockConfiguration(Instant.now(), LOCK_NAME, Duration.ofSeconds(30), Duration.ZERO)
        );
        assertTrue(remoteReplicaLock.isPresent());

        try {
            // Пока другая реплика удерживает outboxPublishingLock, публикация не выполняется
            outboxEventPublisher.scheduledPublish();

            verifyNoInteractions(kafkaTemplate);
            OutboxMessage stillPending = outboxRepository.findById(message.getId()).orElseThrow();
            assertEquals(OutboxStatus.PENDING, stillPending.getStatus());
        } finally {
            remoteReplicaLock.get().unlock();
        }

        // После освобождения замка следующей итерацией публикация проходит штатно
        outboxEventPublisher.scheduledPublish();

        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        OutboxMessage published = outboxRepository.findById(message.getId()).orElseThrow();
        assertEquals(OutboxStatus.SENT, published.getStatus());
    }

    private CompletableFuture<SendResult<String, String>> completedSendFuture(String topic, String key, String payload) {
        RecordMetadata metadata = new RecordMetadata(
                new TopicPartition(topic, 0),
                0, 0, System.currentTimeMillis(), 0, 0
        );
        ProducerRecord<String, String> dummyRecord = new ProducerRecord<>(topic, key, payload);
        return CompletableFuture.completedFuture(new SendResult<>(dummyRecord, metadata));
    }
}
