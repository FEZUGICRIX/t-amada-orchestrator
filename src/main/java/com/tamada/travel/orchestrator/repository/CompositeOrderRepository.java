package com.tamada.travel.orchestrator.repository;

import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CompositeOrderRepository
        extends JpaRepository<CompositeOrder, UUID> {

    @Override
    @EntityGraph(attributePaths = {"bookingSteps", "customerContact"})
    Optional<CompositeOrder> findById(UUID id);

    Page<CompositeOrder> findByStatus(OrderStatus status, Pageable pageable);

    @EntityGraph(attributePaths = "bookingSteps")
    List<CompositeOrder> findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            OrderStatus status,
            Instant cutoff
    );

    @EntityGraph(attributePaths = "bookingSteps")
    List<CompositeOrder> findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            OrderStatus status,
            Instant cutoff,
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
