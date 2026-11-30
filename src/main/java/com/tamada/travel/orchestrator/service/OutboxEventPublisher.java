package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.config.OutboxKafkaProperties;
import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import io.micrometer.core.instrument.Gauge;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.core.LockAssert;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Фоновый воркер публикации Outbox-событий в Apache Kafka (Transactional Outbox Pattern).
 * <p>
 * Координация между распределёнными репликами оркестратора обеспечивается через ShedLock
 * ({@code @SchedulerLock(name = "outboxPublishingLock", ...)}) без пессимистичной блокировки строк БД.
 * <p>
 * Ключевые гарантии:
 * <ul>
 *     <li>Выборка через {@link Slice} без лишнего {@code SELECT count(*)};</li>
 *     <li>Изоляция ошибок по {@code aggregateId}: сбой события заказа A приостанавливает только события заказа A,
 *     не вызывая глобального Head-of-Line blocking для остальных заказов;</li>
 *     <li>Контролируемый exponential backoff при временных сбоях Kafka: перевод в DLQ или {@code FAILED}
 *     происходит только после исчерпания {@code maxRetries}.</li>
 * </ul>
 */
@Service
@Slf4j
public class OutboxEventPublisher {

    private static final int MAX_BATCHES_PER_RUN = 20;

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final OutboxKafkaProperties properties;
    private final SagaMetrics metrics;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public OutboxEventPublisher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            OutboxKafkaProperties properties,
            SagaMetrics metrics,
            TransactionTemplate transactionTemplate
    ) {
        this(outboxRepository, kafkaTemplate, properties, metrics, transactionTemplate, Clock.systemUTC());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OutboxEventPublisher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            OutboxKafkaProperties properties,
            SagaMetrics metrics,
            TransactionTemplate transactionTemplate,
            Clock clock
    ) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
        this.metrics = metrics;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();

        if (metrics != null && metrics.getRegistry() != null) {
            Gauge.builder("orchestrator.outbox.pending.backlog", outboxRepository,
                    repo -> repo.countByStatus(OutboxStatus.PENDING))
                    .description("Current number of pending outbox messages waiting to be published to Kafka")
                    .register(metrics.getRegistry());
        }
    }

    @Scheduled(
            fixedDelayString = "${outbox.publisher.fixed-delay:2s}",
            initialDelayString = "${outbox.publisher.initial-delay:1s}"
    )
    @SchedulerLock(
            name = "outboxPublishingLock",
            lockAtLeastFor = "${outbox.publisher.lock-at-least-for:PT0S}",
            lockAtMostFor = "${outbox.publisher.lock-at-most-for:PT2M}"
    )
    public void scheduledPublish() {
        if (!properties.enabled() || kafkaTemplate == null) {
            return;
        }
        LockAssert.assertLocked();
        publishPendingEvents();
    }

    public int publishPendingEvents() {
        int totalPublished = 0;
        int batchCount = 0;
        Set<String> failedAggregates = new HashSet<>();

        while (batchCount < MAX_BATCHES_PER_RUN) {
            Slice<OutboxMessage> pendingSlice = fetchPendingBatch(properties.batchSize());
            if (pendingSlice == null || !pendingSlice.hasContent()) {
                break;
            }

            List<OutboxMessage> pendingMessages = pendingSlice.getContent();
            batchCount++;
            log.debug("Found {} pending outbox message(s) to publish (batch {}/{}, limit={}, hasNext={})",
                    pendingMessages.size(), batchCount, MAX_BATCHES_PER_RUN, properties.batchSize(), pendingSlice.hasNext());

            int batchPublished = publishBatch(pendingMessages, failedAggregates);
            totalPublished += batchPublished;

            if (batchPublished == 0 || !pendingSlice.hasNext()) {
                break;
            }
        }

        return totalPublished;
    }

    protected Slice<OutboxMessage> fetchPendingBatch(int batchSize) {
        Pageable pageable = PageRequest.of(0, batchSize);
        Slice<OutboxMessage> slice = outboxRepository.findReadyPendingMessages(Instant.now(clock), pageable);
        return slice != null ? slice : new SliceImpl<>(List.of(), pageable, false);
    }

    private int publishBatch(List<OutboxMessage> pendingMessages, Set<String> failedAggregates) {
        List<OutboxMessage> processedMessages = new ArrayList<>(pendingMessages.size());
        int batchPublished = 0;

        for (OutboxMessage message : pendingMessages) {
            String aggregateId = message.getAggregateId();
            if (aggregateId != null && failedAggregates.contains(aggregateId)) {
                // Skip subsequent events for the same aggregate to preserve strict per-order FIFO ordering
                continue;
            }

            boolean sent = sendAndUpdateState(message);
            processedMessages.add(message);
            if (sent) {
                batchPublished++;
            } else if (aggregateId != null) {
                failedAggregates.add(aggregateId);
            }
        }

        saveMessageStatuses(processedMessages);
        return batchPublished;
    }

    public boolean publishSingleMessage(OutboxMessage message) {
        boolean sent = sendAndUpdateState(message);
        saveMessageStatuses(List.of(message));
        return sent;
    }

    private boolean sendAndUpdateState(OutboxMessage message) {
        if (kafkaTemplate == null) {
            String error = "KafkaTemplate is not configured";
            log.warn("{}, marking outbox message id={} as FAILED", error, message.getId());
            message.markFailed(error);
            if (metrics != null) {
                metrics.incrementOutboxFailed(message.getEventType());
            }
            return false;
        }

        String topic = properties.topic();
        String key = message.getAggregateId();
        String payload = message.getPayload();
        ProducerRecord<String, String> record = buildProducerRecord(topic, key, payload, message);

        try {
            kafkaTemplate.send(record).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            message.markSent();
            if (metrics != null) {
                metrics.incrementOutboxPublished(message.getEventType());
            }
            log.info("Successfully published outbox event id={} eventType={} for aggregateId={} to topic {}",
                    message.getId(), message.getEventType(), key, topic);
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            int nextAttempt = message.getRetryCount() + 1;

            if (nextAttempt < properties.maxRetries()) {
                Duration backoff = computeBackoff(nextAttempt);
                Instant nextRetryAt = Instant.now(clock).plus(backoff);
                message.scheduleRetry(nextRetryAt, errorMsg);
                log.warn("Failed to publish outbox event id={} (attempt {}/{}), scheduled retry at {}: {}",
                        message.getId(), nextAttempt, properties.maxRetries(), nextRetryAt, errorMsg);
                return false;
            }

            log.error("Exhausted {} retry attempts for outbox event id={} on topic {}: {}",
                    properties.maxRetries(), message.getId(), topic, errorMsg);

            if (properties.dlqEnabled()) {
                forwardToDeadLetterQueue(message, record, e, errorMsg);
            } else {
                message.markFailed(errorMsg);
                if (metrics != null) {
                    metrics.incrementOutboxFailed(message.getEventType());
                }
            }
            return false;
        }
    }

    private Duration computeBackoff(int attempt) {
        long baseMillis = Math.max(100L, properties.retryInitialDelay().toMillis());
        long maxMillis = Math.max(baseMillis, properties.retryMaxDelay().toMillis());
        long shift = Math.min(attempt - 1, 10);
        long computed = baseMillis * (1L << shift);
        return Duration.ofMillis(Math.min(computed, maxMillis));
    }

    private ProducerRecord<String, String> buildProducerRecord(
            String topic,
            String key,
            String payload,
            OutboxMessage message
    ) {
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, key, payload);
        if (message.getEventType() != null) {
            record.headers().add(new RecordHeader("eventType", message.getEventType().getBytes(StandardCharsets.UTF_8)));
        }
        if (message.getAggregateType() != null) {
            record.headers().add(new RecordHeader("aggregateType", message.getAggregateType().getBytes(StandardCharsets.UTF_8)));
        }
        if (message.getId() != null) {
            record.headers().add(new RecordHeader("outboxId", message.getId().toString().getBytes(StandardCharsets.UTF_8)));
        }
        return record;
    }

    @Transactional
    public void saveMessageStatus(OutboxMessage message) {
        if (message != null) {
            saveMessageStatuses(List.of(message));
        }
    }

    @Transactional
    public void saveMessageStatuses(List<OutboxMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> doSaveMessageStatuses(messages));
            return;
        }
        doSaveMessageStatuses(messages);
    }

    private void doSaveMessageStatuses(List<OutboxMessage> messages) {
        Map<OutboxStatus, List<UUID>> terminalIdsByStatus = new EnumMap<>(OutboxStatus.class);
        Map<OutboxStatus, Instant> processedAtByStatus = new EnumMap<>(OutboxStatus.class);
        List<OutboxMessage> individualSaves = new ArrayList<>();

        for (OutboxMessage message : messages) {
            if (message.getId() == null) {
                individualSaves.add(message);
                continue;
            }
            if (message.getStatus() == OutboxStatus.SENT) {
                terminalIdsByStatus.computeIfAbsent(OutboxStatus.SENT, ignored -> new ArrayList<>())
                        .add(message.getId());
                if (message.getProcessedAt() != null) {
                    processedAtByStatus.putIfAbsent(OutboxStatus.SENT, message.getProcessedAt());
                }
            } else {
                // Retry schedules (PENDING with retryCount/nextRetryAt/lastError), FAILED, DEAD_LETTER
                // persist full error/retry metadata via saveAll
                individualSaves.add(message);
            }
        }

        for (Map.Entry<OutboxStatus, List<UUID>> entry : terminalIdsByStatus.entrySet()) {
            OutboxStatus status = entry.getKey();
            Instant processedAt = processedAtByStatus.getOrDefault(status, Instant.now(clock));
            outboxRepository.updateStatusByIds(entry.getValue(), status, processedAt);
        }

        if (!individualSaves.isEmpty()) {
            outboxRepository.saveAll(individualSaves);
        }
    }

    private void forwardToDeadLetterQueue(
            OutboxMessage message,
            ProducerRecord<String, String> originalRecord,
            Exception failure,
            String errorMsg
    ) {
        String dlqTopic = properties.dlqTopic();
        ProducerRecord<String, String> dlqRecord = new ProducerRecord<>(dlqTopic, originalRecord.key(), originalRecord.value());
        originalRecord.headers().forEach(h -> dlqRecord.headers().add(h));
        dlqRecord.headers().add(new RecordHeader("x-original-topic", properties.topic().getBytes(StandardCharsets.UTF_8)));
        dlqRecord.headers().add(new RecordHeader("x-exception-message", errorMsg.getBytes(StandardCharsets.UTF_8)));
        dlqRecord.headers().add(new RecordHeader("x-failed-at", Instant.now(clock).toString().getBytes(StandardCharsets.UTF_8)));

        try {
            kafkaTemplate.send(dlqRecord).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
            message.markDeadLetter(errorMsg);
            if (metrics != null) {
                metrics.incrementOutboxDlq(message.getEventType());
            }
            log.warn("Routed failed outbox event id={} to DLQ topic {}", message.getId(), dlqTopic);
        } catch (Exception dlqEx) {
            if (dlqEx instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.error("Failed to forward outbox event id={} to DLQ topic {}: {}", message.getId(), dlqTopic, dlqEx.getMessage());
            message.markFailed("Primary: " + errorMsg + " | DLQ: " + dlqEx.getMessage());
            if (metrics != null) {
                metrics.incrementOutboxFailed(message.getEventType());
            }
        }
    }
}
