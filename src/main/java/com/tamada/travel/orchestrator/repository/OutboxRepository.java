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

    @Query("""
            SELECT m
            FROM OutboxMessage m
            WHERE m.status = com.tamada.travel.orchestrator.model.OutboxStatus.PENDING
              AND (m.nextRetryAt IS NULL OR m.nextRetryAt <= :now)
            ORDER BY m.createdAt ASC
            """)
    Slice<OutboxMessage> findReadyPendingMessages(@Param("now") Instant now, Pageable pageable);

    List<OutboxMessage> findByStatusOrderByCreatedAtAsc(OutboxStatus status);

    List<OutboxMessage> findByAggregateId(String aggregateId);

    long countByStatus(OutboxStatus status);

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
