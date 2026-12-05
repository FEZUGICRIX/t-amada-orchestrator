package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.config.OutboxKafkaProperties;
import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import net.javacrumbs.shedlock.core.LockAssert;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxEventPublisherTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC);

    @Mock
    private OutboxService outboxService;

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    private OutboxKafkaProperties properties;
    private OutboxEventPublisher publisher;

    @BeforeEach
    void setUp() {
        properties = new OutboxKafkaProperties(
                true,
                "tamada.order-events",
                true,
                "tamada.order-events.DLQ",
                10,
                Duration.ofSeconds(2),
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                Duration.ofMinutes(2),
                Duration.ZERO,
                3,
                Duration.ofSeconds(5),
                Duration.ofMinutes(5)
        );
        publisher = new OutboxEventPublisher(outboxService, kafkaTemplate, properties, null, FIXED_CLOCK);
    }

    @Test
    void shouldPublishPendingMessagesToKafkaAndSaveStatusesViaOutboxService() {
        UUID orderId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        OutboxMessage message = createMessage(messageId, orderId.toString(), "ORDER_COMPLETED", "{\"orderId\":\"" + orderId + "\"}");

        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(message), PageRequest.of(0, 10), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", orderId.toString(), message.getPayload()));

        int publishedCount = publisher.publishPendingEvents();

        assertEquals(1, publishedCount);
        assertEquals(OutboxStatus.SENT, message.getStatus());
        assertNotNull(message.getProcessedAt());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, String>> recordCaptor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(recordCaptor.capture());

        ProducerRecord<String, String> captured = recordCaptor.getValue();
        assertEquals("tamada.order-events", captured.topic());
        assertEquals(orderId.toString(), captured.key());
        assertEquals(message.getPayload(), captured.value());
        assertNotNull(captured.headers().lastHeader("eventType"));
        assertEquals("ORDER_COMPLETED", new String(captured.headers().lastHeader("eventType").value()));

        verify(outboxService).saveMessageStatuses(List.of(message));
    }

    @Test
    void shouldSaveAllProcessedMessagesInSingleBatchCall() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID id3 = UUID.randomUUID();
        OutboxMessage m1 = createMessage(id1, "order-1", "ORDER_CREATED", "{}");
        OutboxMessage m2 = createMessage(id2, "order-2", "ORDER_PROCESSING", "{}");
        OutboxMessage m3 = createMessage(id3, "order-3", "ORDER_COMPLETED", "{}");

        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(m1, m2, m3), PageRequest.of(0, 10), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", "order", "{}"));

        int publishedCount = publisher.publishPendingEvents();

        assertEquals(3, publishedCount);
        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
        verify(outboxService, times(1)).saveMessageStatuses(List.of(m1, m2, m3));
    }

    @Test
    void shouldRefetchAfterLastSliceBecauseSentHeadsCanReleaseSuccessors() {
        OutboxKafkaProperties batchOfTwo = new OutboxKafkaProperties(
                true, "tamada.order-events", false, "tamada.order-events.DLQ", 2,
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2)
        );
        OutboxEventPublisher smallBatchPublisher = new OutboxEventPublisher(outboxService, kafkaTemplate, batchOfTwo, null, FIXED_CLOCK);

        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        OutboxMessage m1 = createMessage(id1, "order-1", "ORDER_CREATED", "{}");
        OutboxMessage m2 = createMessage(id2, "order-2", "ORDER_COMPLETED", "{}");

        when(outboxService.fetchPendingBatch(2))
                .thenReturn(new SliceImpl<>(List.of(m1, m2), PageRequest.of(0, 2), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", "order", "{}"));

        int publishedCount = smallBatchPublisher.publishPendingEvents();

        assertEquals(2, publishedCount);
        verify(outboxService, times(2)).fetchPendingBatch(2);
        verify(outboxService, times(1)).saveMessageStatuses(List.of(m1, m2));
    }

    @Test
    void shouldFetchNextBatchWhenSliceHasNext() {
        OutboxKafkaProperties batchOfOne = new OutboxKafkaProperties(
                true, "tamada.order-events", false, "tamada.order-events.DLQ", 1,
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2)
        );
        OutboxEventPublisher singleBatchPublisher = new OutboxEventPublisher(outboxService, kafkaTemplate, batchOfOne, null, FIXED_CLOCK);

        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        OutboxMessage m1 = createMessage(id1, "order-1", "ORDER_CREATED", "{}");
        OutboxMessage m2 = createMessage(id2, "order-2", "ORDER_COMPLETED", "{}");

        when(outboxService.fetchPendingBatch(1))
                .thenReturn(new SliceImpl<>(List.of(m1), PageRequest.of(0, 1), true))
                .thenReturn(new SliceImpl<>(List.of(m2), PageRequest.of(0, 1), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", "order", "{}"));

        int publishedCount = singleBatchPublisher.publishPendingEvents();

        assertEquals(2, publishedCount);
        verify(outboxService, times(3)).fetchPendingBatch(1);
        verify(outboxService).saveMessageStatuses(List.of(m1));
        verify(outboxService).saveMessageStatuses(List.of(m2));
    }

    @Test
    void shouldReturnZeroWhenNoPendingMessages() {
        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(), PageRequest.of(0, 10), false));

        int publishedCount = publisher.publishPendingEvents();

        assertEquals(0, publishedCount);
        verifyNoInteractions(kafkaTemplate);
        verify(outboxService, never()).saveMessageStatuses(any());
    }

    @Test
    void shouldPreservePerAggregateFifoOrderingAndNotBlockOtherOrdersOnTransientFailure() {
        UUID orderA = UUID.randomUUID();
        UUID orderB = UUID.randomUUID();

        OutboxMessage a1 = createMessage(UUID.randomUUID(), orderA.toString(), "ORDER_CREATED", "{}");
        OutboxMessage a2 = createMessage(UUID.randomUUID(), orderA.toString(), "ORDER_PROCESSING", "{}");
        OutboxMessage a3 = createMessage(UUID.randomUUID(), orderA.toString(), "ORDER_COMPLETED", "{}");
        OutboxMessage b1 = createMessage(UUID.randomUUID(), orderB.toString(), "ORDER_CREATED", "{}");

        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(a1, a2, a3, b1), PageRequest.of(0, 10), false));

        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Transient Kafka glitch"));

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", orderA.toString(), "{}")) // a1 ok
                .thenReturn(failedFuture)                                                          // a2 fails
                .thenReturn(completedSendFuture("tamada.order-events", orderB.toString(), "{}")); // b1 ok!

        int publishedCount = publisher.publishPendingEvents();

        // a1 and b1 published; a2 scheduled for retry; a3 skipped to preserve orderA FIFO without blocking orderB
        assertEquals(2, publishedCount);
        assertEquals(OutboxStatus.SENT, a1.getStatus());
        assertEquals(OutboxStatus.PENDING, a2.getStatus());
        assertEquals(1, a2.getRetryCount());
        assertEquals(Instant.parse("2026-11-28T12:00:05Z"), a2.getNextRetryAt());
        assertEquals(OutboxStatus.PENDING, a3.getStatus());
        assertEquals(0, a3.getRetryCount());
        assertEquals(OutboxStatus.SENT, b1.getStatus());

        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
        verify(outboxService).saveMessageStatuses(List.of(a1, a2, b1));
    }

    @Test
    void shouldForwardToDlqOnlyAfterMaxRetriesExhausted() {
        UUID messageId = UUID.randomUUID();
        OutboxMessage message = createMessage(messageId, "order-123", "ORDER_CREATED", "{}");
        // Already failed 2 times previously (maxRetries = 3)
        ReflectionTestUtils.setField(message, "retryCount", 2);

        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Primary topic down"));

        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(failedFuture)
                .thenReturn(completedSendFuture("tamada.order-events.DLQ", "order-123", "{}"));

        boolean result = publisher.publishSingleMessage(message);

        assertFalse(result);
        assertEquals(OutboxStatus.DEAD_LETTER, message.getStatus());
        verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
        verify(outboxService).saveMessageStatus(message);
    }

    @Test
    void shouldScheduleRetryBeforeMaxRetriesWithoutSendingToDlq() {
        UUID messageId = UUID.randomUUID();
        OutboxMessage message = createMessage(messageId, "order-123", "ORDER_CREATED", "{}");

        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Temporary timeout"));

        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failedFuture);

        boolean result = publisher.publishSingleMessage(message);

        assertFalse(result);
        assertEquals(OutboxStatus.PENDING, message.getStatus());
        assertEquals(1, message.getRetryCount());
        assertNotNull(message.getNextRetryAt());
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(outboxService).saveMessageStatus(message);
    }

    @Test
    void shouldMarkFailedWhenKafkaTemplateIsNull() {
        OutboxEventPublisher publisherWithoutKafka = new OutboxEventPublisher(outboxService, null, properties, null, FIXED_CLOCK);
        UUID messageId = UUID.randomUUID();
        OutboxMessage message = createMessage(messageId, "order-123", "ORDER_CREATED", "{}");

        boolean result = publisherWithoutKafka.publishSingleMessage(message);

        assertFalse(result);
        assertEquals(OutboxStatus.FAILED, message.getStatus());
        assertNotNull(message.getProcessedAt());
        verify(outboxService).saveMessageStatus(message);
    }

    @Test
    void shouldSkipWhenPublisherDisabled() {
        OutboxKafkaProperties disabledProps = new OutboxKafkaProperties(
                false, "tamada.order-events", false, "tamada.order-events.DLQ", 10,
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2)
        );
        OutboxEventPublisher disabledPublisher = new OutboxEventPublisher(outboxService, kafkaTemplate, disabledProps, null, FIXED_CLOCK);

        disabledPublisher.scheduledPublish();

        verifyNoInteractions(outboxService);
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void shouldPublishPendingEventsOnScheduledTriggerWhenLockHeld() {
        UUID messageId = UUID.randomUUID();
        OutboxMessage message = createMessage(messageId, "order-1", "ORDER_CREATED", "{}");
        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(message), PageRequest.of(0, 10), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", "order-1", "{}"));

        LockAssert.TestHelper.makeAllAssertsPass(true);
        try {
            publisher.scheduledPublish();
        } finally {
            LockAssert.TestHelper.makeAllAssertsPass(false);
        }

        assertEquals(OutboxStatus.SENT, message.getStatus());
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(outboxService).saveMessageStatuses(List.of(message));
    }

    @Test
    void shouldFailFastWhenScheduledPublishInvokedWithoutShedLock() {
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> publisher.scheduledPublish());
        assertTrue(ex.getMessage().contains("locked"));
        verifyNoInteractions(outboxService);
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void shouldStopBeforeNextSendWhenLeaseReserveIsReachedAndPersistCompletedPrefix() {
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        OutboxEventPublisher bounded = new OutboxEventPublisher(outboxService, kafkaTemplate, properties,
                null, FIXED_CLOCK, ticks::get);
        OutboxMessage first = createMessage(UUID.randomUUID(), "first", "ORDER_CREATED", "{}");
        OutboxMessage second = createMessage(UUID.randomUUID(), "second", "ORDER_CREATED", "{}");
        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(first, second), PageRequest.of(0, 10), true));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            ticks.set(Duration.ofMinutes(2).minusSeconds(1).toNanos());
            return completedSendFuture("tamada.order-events", "first", "{}");
        });

        assertEquals(1, bounded.publishPendingEvents());

        assertEquals(OutboxStatus.SENT, first.getStatus());
        assertEquals(OutboxStatus.PENDING, second.getStatus());
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(outboxService).saveMessageStatuses(List.of(first));
        verify(outboxService, times(1)).fetchPendingBatch(10);
    }

    @Test
    void shouldLeaveMessagesUntouchedWhenFetchUsesRemainingLeaseBudget() {
        var ticks = new java.util.concurrent.atomic.AtomicLong();
        OutboxEventPublisher bounded = new OutboxEventPublisher(outboxService, kafkaTemplate, properties,
                null, FIXED_CLOCK, ticks::get);
        OutboxMessage message = createMessage(UUID.randomUUID(), "order", "ORDER_CREATED", "{}");
        when(outboxService.fetchPendingBatch(10)).thenAnswer(invocation -> {
            ticks.set(Duration.ofMinutes(2).toNanos());
            return new SliceImpl<>(List.of(message), PageRequest.of(0, 10), false);
        });

        assertEquals(0, bounded.publishPendingEvents());

        assertEquals(OutboxStatus.PENDING, message.getStatus());
        verifyNoInteractions(kafkaTemplate);
        verify(outboxService, never()).saveMessageStatuses(any());
    }

    @Test
    void shouldDrainSameAggregateSuccessorsEvenWhenEachHeadSliceHasNoNext() {
        OutboxMessage first = createMessage(UUID.randomUUID(), "same-order", "FIRST", "{}");
        OutboxMessage second = createMessage(UUID.randomUUID(), "same-order", "SECOND", "{}");
        when(outboxService.fetchPendingBatch(10))
                .thenReturn(new SliceImpl<>(List.of(first), PageRequest.of(0, 10), false))
                .thenReturn(new SliceImpl<>(List.of(second), PageRequest.of(0, 10), false))
                .thenReturn(new SliceImpl<>(List.of(), PageRequest.of(0, 10), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", "same-order", "{}"));

        assertEquals(2, publisher.publishPendingEvents());

        assertEquals(OutboxStatus.SENT, first.getStatus());
        assertEquals(OutboxStatus.SENT, second.getStatus());
        var ordered = inOrder(outboxService);
        ordered.verify(outboxService).saveMessageStatuses(List.of(first));
        ordered.verify(outboxService).saveMessageStatuses(List.of(second));
    }

    @Test
    void shouldReservePrimaryDlqAndPersistenceBeforeFetchingWithoutAffectingDirectPublish() {
        OutboxKafkaProperties shortLease = new OutboxKafkaProperties(
                true, "events", true, "events.DLQ", 10, Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(37), Duration.ZERO);
        OutboxEventPublisher bounded = new OutboxEventPublisher(outboxService, kafkaTemplate, shortLease,
                null, FIXED_CLOCK);

        assertEquals(0, bounded.publishPendingEvents());
        verifyNoInteractions(outboxService, kafkaTemplate);

        OutboxMessage message = createMessage(UUID.randomUUID(), "order", "ORDER_CREATED", "{}");
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("events", "order", "{}"));
        assertTrue(bounded.publishSingleMessage(message));
        verify(outboxService).saveMessageStatus(message);
    }

    @Test
    void shouldBoundRepeatedHeadRefetchesToTwentyBatches() {
        when(outboxService.fetchPendingBatch(10)).thenAnswer(invocation -> new SliceImpl<>(
                List.of(createMessage(UUID.randomUUID(), "same-order", "NEXT", "{}")),
                PageRequest.of(0, 10), false));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(completedSendFuture("tamada.order-events", "same-order", "{}"));

        assertEquals(20, publisher.publishPendingEvents());
        verify(outboxService, times(20)).fetchPendingBatch(10);
        verify(kafkaTemplate, times(20)).send(any(ProducerRecord.class));
    }

    private OutboxMessage createMessage(UUID id, String aggregateId, String eventType, String payload) {
        OutboxMessage message = new OutboxMessage("COMPOSITE_ORDER", aggregateId, eventType, payload);
        ReflectionTestUtils.setField(message, "id", id);
        return message;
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
