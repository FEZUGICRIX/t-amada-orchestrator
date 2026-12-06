package com.tamada.travel.orchestrator.repository;

import org.jspecify.annotations.NullMarked;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@NullMarked
public interface CompositeOrderRepository
        extends JpaRepository<CompositeOrder, UUID> {

    @Override
    @EntityGraph(attributePaths = {"bookingSteps", "customerContact"})
    Optional<CompositeOrder> findById(UUID id);

    @Override
    @EntityGraph(attributePaths = "customerContact")
    Page<CompositeOrder> findAll(Pageable pageable);

    @EntityGraph(attributePaths = "customerContact")
    Page<CompositeOrder> findByStatus(OrderStatus status, Pageable pageable);

    @EntityGraph(attributePaths = "bookingSteps")
    List<CompositeOrder> findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            OrderStatus status,
            Instant cutoff
    );

    // Watchdog discovery uses order IDs; keep booking collections out of each scan.
    @EntityGraph(attributePaths = "customerContact")
    List<CompositeOrder> findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            OrderStatus status,
            Instant cutoff,
            Pageable pageable
    );

    @EntityGraph(attributePaths = "customerContact")
    @Query("""
            select o from CompositeOrder o
            where o.status = :status and o.updatedAt < :cutoff
              and (o.updatedAt > :afterUpdatedAt
                   or (o.updatedAt = :afterUpdatedAt and o.id > :afterId))
            order by o.updatedAt asc, o.id asc
            """)
    List<CompositeOrder> findStuckOrdersAfter(
            @Param("status") OrderStatus status,
            @Param("cutoff") Instant cutoff,
            @Param("afterUpdatedAt") Instant afterUpdatedAt,
            @Param("afterId") UUID afterId,
            Pageable pageable
    );

    @EntityGraph(attributePaths = "bookingSteps")
    List<CompositeOrder> findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            List<OrderStatus> statuses,
            Instant cutoff
    );

    @EntityGraph(attributePaths = "bookingSteps")
    List<CompositeOrder> findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            List<OrderStatus> statuses,
            Instant cutoff,
            Pageable pageable
    );
}
