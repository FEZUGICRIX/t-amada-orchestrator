package com.tamada.travel.orchestrator.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;
import java.util.UUID;

import static org.hibernate.annotations.UuidGenerator.Style.VERSION_7;

@Entity
@Table(name = "outbox_messages")
@EntityListeners(AuditingEntityListener.class)
@NoArgsConstructor
@Getter
public class OutboxMessage {

    @Id
    @UuidGenerator(style = VERSION_7)
    private UUID id;

    @Column(name = "aggregate_type", nullable = false)
    private String aggregateType;

    @Column(name = "aggregate_id", nullable = false)
    private String aggregateId;

    @Column(name = "event_type", nullable = false)
    private String eventType;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 50)
    private OutboxStatus status;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "processed_at")
    private Instant processedAt;

    @Column(name = "retry_count", nullable = false)
    private int retryCount = 0;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    public OutboxMessage(
            String aggregateType,
            String aggregateId,
            String eventType,
            String payload
    ) {
        this.aggregateType = aggregateType;
        this.aggregateId = aggregateId;
        this.eventType = eventType;
        this.payload = payload;
        this.status = OutboxStatus.PENDING;
        this.retryCount = 0;
    }

    public void markSent() {
        this.status = OutboxStatus.SENT;
        this.processedAt = Instant.now();
        this.nextRetryAt = null;
        this.lastError = null;
    }

    public void markProcessed() {
        markSent();
    }

    public void scheduleRetry(Instant nextRetryAt, String error) {
        this.status = OutboxStatus.PENDING;
        this.retryCount++;
        this.nextRetryAt = nextRetryAt;
        this.lastError = truncateError(error);
    }

    public void markFailed() {
        markFailed(null);
    }

    public void markFailed(String error) {
        this.status = OutboxStatus.FAILED;
        this.processedAt = Instant.now();
        this.nextRetryAt = null;
        if (error != null) {
            this.lastError = truncateError(error);
        }
    }

    public void markDeadLetter() {
        markDeadLetter(null);
    }

    public void markDeadLetter(String error) {
        this.status = OutboxStatus.DEAD_LETTER;
        this.processedAt = Instant.now();
        this.nextRetryAt = null;
        if (error != null) {
            this.lastError = truncateError(error);
        }
    }

    private static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 2000 ? error.substring(0, 2000) : error;
    }
}
