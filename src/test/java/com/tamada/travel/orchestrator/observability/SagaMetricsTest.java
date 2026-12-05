package com.tamada.travel.orchestrator.observability;

import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.OrderStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class SagaMetricsTest {

    private SimpleMeterRegistry registry;
    private SagaMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new SagaMetrics(registry);
    }

    @Test
    void shouldAccumulateUnknownTagsWithoutChangingMetricCardinality() {
        metrics.incrementOrderCounter(null);
        metrics.incrementOrderCounter(null);
        metrics.incrementStepExecution(null, null);
        metrics.incrementStepRetry(null, null);
        metrics.incrementCompensation(null, false);
        metrics.incrementRecovery(null, false);

        assertEquals(2.0, registry.get("orchestrator.saga.orders.total").tag("status", "UNKNOWN").counter().count());
        assertEquals(1.0, registry.get("orchestrator.saga.steps.total")
                .tags("type", "UNKNOWN", "status", "UNKNOWN").counter().count());
        assertEquals(1.0, registry.get("orchestrator.booking.client.retries.total")
                .tags("service", "UNKNOWN", "operation", "UNKNOWN").counter().count());
        assertEquals(1.0, registry.get("orchestrator.saga.compensations.total")
                .tags("type", "UNKNOWN", "mode", "FULL").counter().count());
        assertEquals(1.0, registry.get("orchestrator.saga.recovery.total")
                .tags("mode", "UNKNOWN", "outcome", "FAILURE").counter().count());
        assertEquals(5, registry.getMeters().size());
    }

    @Test
    void shouldIgnoreInvalidDurationsAndRecordClientOutcomeAndOperation() {
        metrics.recordBookingClientDuration(BookingType.FLIGHT, "cancel", false, null);
        metrics.recordBookingClientDuration(BookingType.FLIGHT, "cancel", false, Duration.ofNanos(-1));
        metrics.recordOrderDuration(null, Duration.ofNanos(-1));
        assertEquals(0, registry.getMeters().size());

        metrics.recordBookingClientDuration(BookingType.FLIGHT, "cancel", false, Duration.ofMillis(25));
        metrics.recordBookingClientDuration(BookingType.FLIGHT, "cancel", false, Duration.ZERO);
        var timer = registry.get("orchestrator.booking.client.duration")
                .tags("service", "FLIGHT", "operation", "cancel", "outcome", "FAILURE").timer();
        assertEquals(2, timer.count());
        assertEquals(25.0, timer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS));
    }

    @Test
    void shouldRecordMetricsCorrectly() {
        metrics.recordOrderDuration(OrderStatus.COMPLETED, Duration.ofSeconds(2));
        assertNotNull(registry.find("orchestrator.saga.order.duration").tag("status", "COMPLETED").timer());
        assertEquals(1, registry.find("orchestrator.saga.order.duration").tag("status", "COMPLETED").timer().count());

        metrics.incrementOrderCounter(OrderStatus.COMPLETED);
        assertEquals(1.0, registry.find("orchestrator.saga.orders.total").tag("status", "COMPLETED").counter().count());

        metrics.incrementStepExecution(BookingType.FLIGHT, BookingStatus.CONFIRMED);
        assertEquals(1.0, registry.find("orchestrator.saga.steps.total").tag("type", "FLIGHT").tag("status", "CONFIRMED").counter().count());

        metrics.incrementStepRetry(BookingType.HOTEL, "book");
        assertEquals(1.0, registry.find("orchestrator.booking.client.retries.total").tag("service", "HOTEL").tag("operation", "book").counter().count());

        metrics.incrementCompensation(BookingType.FLIGHT, true);
        assertEquals(1.0, registry.find("orchestrator.saga.compensations.total").tag("type", "FLIGHT").tag("mode", "PARTIAL").counter().count());

        metrics.incrementOutboxPublished("ORDER_COMPLETED");
        assertEquals(1.0, registry.find("orchestrator.outbox.published.total").tag("eventType", "ORDER_COMPLETED").counter().count());

        metrics.incrementOutboxDlq("ORDER_FAILED");
        assertEquals(1.0, registry.find("orchestrator.outbox.dlq.total").tag("eventType", "ORDER_FAILED").counter().count());
    }
}
