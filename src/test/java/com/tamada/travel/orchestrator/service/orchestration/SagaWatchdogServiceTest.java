package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.CompositeOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SagaWatchdogServiceTest {

    @Mock
    private CompositeOrderRepository repository;

    @Mock
    private CompositeOrderService orderService;

    private final Instant fixedNow = Instant.parse("2026-11-21T12:00:00Z");
    private Clock clock;
    private SagaWatchdogService watchdogService;

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(fixedNow, ZoneId.of("UTC"));
        watchdogService = new SagaWatchdogService(repository, orderService, clock);
    }

    @Test
    void shouldPerformMaintenanceOnBothProcessingAndCancellingOrders() {
        CompositeOrder processingOrder = CompositeOrder.create();
        UUID processingId = UUID.randomUUID();
        ReflectionTestUtils.setField(processingOrder, "id", processingId);
        processingOrder.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());

        CompositeOrder cancellingOrder = CompositeOrder.create();
        UUID cancellingId = UUID.randomUUID();
        ReflectionTestUtils.setField(cancellingOrder, "id", cancellingId);
        cancellingOrder.addBookingStep(BookingType.HOTEL, UUID.randomUUID());

        Instant expectedCutoff = fixedNow.minus(Duration.ofMinutes(2));

        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(eq(OrderStatus.PROCESSING), eq(expectedCutoff), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(List.of(processingOrder));
        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(eq(OrderStatus.CANCELLING), eq(expectedCutoff), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(List.of(cancellingOrder));

        int totalHandled = watchdogService.performMaintenance(Duration.ofMinutes(2));

        assertEquals(2, totalHandled);
        verify(orderService).recoverOrder(processingId);
        verify(orderService).compensateOrder(cancellingId);
    }

    @Test
    void shouldReturnZeroWhenNoStuckOrdersFound() {
        Instant expectedCutoff = fixedNow.minus(Duration.ofMinutes(2));

        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(eq(OrderStatus.PROCESSING), eq(expectedCutoff), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(List.of());
        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(eq(OrderStatus.CANCELLING), eq(expectedCutoff), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(List.of());

        int totalHandled = watchdogService.performMaintenance(Duration.ofMinutes(2));

        assertEquals(0, totalHandled);
        verify(orderService, never()).recoverOrder(any());
        verify(orderService, never()).compensateOrder(any());
    }
    @Test
    void shouldScanPastFailedOldestPageUsingStableCursor() {
        Instant cutoff = fixedNow.minusSeconds(120);
        CompositeOrder first = stuckOrder(1, cutoff.minusSeconds(2));
        CompositeOrder second = stuckOrder(2, cutoff.minusSeconds(2));
        CompositeOrder third = stuckOrder(3, cutoff.minusSeconds(1));
        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                eq(OrderStatus.PROCESSING), eq(cutoff), any())).thenReturn(List.of(first, second));
        when(repository.findStuckOrdersAfter(eq(OrderStatus.PROCESSING), eq(cutoff),
                eq(second.getUpdatedAt()), eq(second.getId()), any())).thenReturn(List.of(third));
        java.util.List<UUID> attempted = new java.util.ArrayList<>();
        int result = watchdogService.processOrdersByStatus(OrderStatus.PROCESSING, cutoff, id -> {
            attempted.add(id);
            if (!id.equals(third.getId())) throw new IllegalStateException("supplier unavailable");
        }, "recovery", 2);
        assertEquals(1, result);
        assertEquals(List.of(first.getId(), second.getId(), third.getId()), attempted);
        verify(repository, never()).findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(any(), any());
    }

    @Test
    void shouldNotFallbackOnEmptyPageOrDatabaseFailure() {
        Instant cutoff = fixedNow.minusSeconds(120);
        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(any(), any(), any()))
                .thenReturn(List.of()).thenThrow(new IllegalStateException("database unavailable"));
        assertEquals(0, watchdogService.processOrdersByStatus(OrderStatus.PROCESSING, cutoff, id -> fail(), "recovery"));
        assertThrows(IllegalStateException.class, () -> watchdogService.processOrdersByStatus(
                OrderStatus.PROCESSING, cutoff, id -> fail(), "recovery"));
        verify(repository, never()).findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(any(), any());
        verify(repository, never()).findStuckOrdersAfter(any(), any(), any(), any(), any());
    }

    @Test
    void shouldKeepCursorBeforeActionAndAttemptEachOrderOnlyOnce() {
        Instant cutoff = fixedNow.minusSeconds(120);
        CompositeOrder first = stuckOrder(1, cutoff.minusSeconds(2));
        CompositeOrder second = stuckOrder(2, cutoff.minusSeconds(1));
        Instant originalTime = first.getUpdatedAt();
        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(any(), any(), any()))
                .thenReturn(List.of(first));
        when(repository.findStuckOrdersAfter(any(), any(), eq(originalTime), eq(first.getId()), any()))
                .thenReturn(List.of(first));
        when(repository.findStuckOrdersAfter(any(), any(), eq(second.getUpdatedAt()), eq(first.getId()), any()))
                .thenReturn(List.of(second));
        java.util.List<UUID> attempted = new java.util.ArrayList<>();
        assertEquals(2, watchdogService.processOrdersByStatus(OrderStatus.PROCESSING, cutoff, id -> {
            attempted.add(id);
            if (id.equals(first.getId())) ReflectionTestUtils.setField(first, "updatedAt", second.getUpdatedAt());
        }, "recovery", 1));
        assertEquals(List.of(first.getId(), second.getId()), attempted);
    }

    @Test
    void shouldBoundScanToTwentyBatches() {
        Instant cutoff = fixedNow.minusSeconds(120);
        CompositeOrder first = stuckOrder(1, cutoff.minusSeconds(100));
        when(repository.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(any(), any(), any()))
                .thenReturn(List.of(first));
        java.util.concurrent.atomic.AtomicInteger id = new java.util.concurrent.atomic.AtomicInteger(1);
        when(repository.findStuckOrdersAfter(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> List.of(stuckOrder(id.incrementAndGet(), cutoff.minusSeconds(100))));
        assertEquals(20, watchdogService.processOrdersByStatus(OrderStatus.PROCESSING, cutoff, ignored -> {}, "recovery", 1));
        verify(repository, times(19)).findStuckOrdersAfter(any(), any(), any(), any(), any());
    }

    private CompositeOrder stuckOrder(int id, Instant updatedAt) {
        CompositeOrder order = CompositeOrder.create();
        ReflectionTestUtils.setField(order, "id", new UUID(0, id));
        ReflectionTestUtils.setField(order, "updatedAt", updatedAt);
        return order;
    }

}
