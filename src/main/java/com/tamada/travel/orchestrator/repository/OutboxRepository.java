package com.tamada.travel.orchestrator.repository;

import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface OutboxRepository extends JpaRepository<OutboxMessage, UUID> {

    Slice<OutboxMessage> findByStatusOrderByCreatedAtAsc(OutboxStatus status, Pageable pageable);

    @Query(value = """
            SELECT head.*
            FROM (
                SELECT DISTINCT ON (aggregate_id) *
                FROM outbox_messages
                WHERE status = 'PENDING'
                ORDER BY aggregate_id, created_at, id
            ) head
            WHERE head.next_retry_at IS NULL OR head.next_retry_at <= :now
            ORDER BY head.created_at, head.id
            """, nativeQuery = true)
    Slice<OutboxMessage> findReadyPendingMessages(@Param("now") Instant now, Pageable pageable);

    List<OutboxMessage> findByStatusOrderByCreatedAtAsc(OutboxStatus status);

    List<OutboxMessage> findByAggregateId(String aggregateId);

    long countByStatus(OutboxStatus status);

    @Query("""
            SELECT m.id FROM OutboxMessage m
            WHERE m.status = com.tamada.travel.orchestrator.model.OutboxStatus.PENDING
            ORDER BY m.createdAt ASC, m.id ASC
            """)
    List<UUID> findPendingIds(Pageable pageable);

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            UPDATE OutboxMessage m
            SET m.status = :status, m.processedAt = :processedAt,
                m.retryCount = :retryCount, m.nextRetryAt = :nextRetryAt, m.lastError = :lastError
            WHERE m.id = :id AND m.createdAt = :createdAt
            """)
    int updateDeliveryMetadata(
            @Param("id") UUID id,
            @Param("createdAt") Instant createdAt,
            @Param("status") OutboxStatus status,
            @Param("processedAt") Instant processedAt,
            @Param("retryCount") int retryCount,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("lastError") String lastError
    );

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            UPDATE OutboxMessage m
            SET m.status = :status,
                m.processedAt = :processedAt,
                m.nextRetryAt = null
            WHERE m.id IN :ids
              AND m.createdAt >= :createdFrom AND m.createdAt < :createdUntil
            """)
    int updateStatusByIdsAndCreatedAtRange(
            @Param("ids") Collection<UUID> ids,
            @Param("status") OutboxStatus status,
            @Param("processedAt") Instant processedAt,
            @Param("createdFrom") Instant createdFrom,
            @Param("createdUntil") Instant createdUntil
    );

    @Modifying(flushAutomatically = true)
    @Transactional
    @Query("""
            UPDATE OutboxMessage m
            SET m.status = :status,
                m.processedAt = :processedAt,
                m.nextRetryAt = null
            WHERE m.id IN :ids
            """)
    int updateStatusByIds(
            @Param("ids") Collection<UUID> ids,
            @Param("status") OutboxStatus status,
            @Param("processedAt") Instant processedAt
    );
}
