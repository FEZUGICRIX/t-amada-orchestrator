package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.dto.OrderOperationHistoryResponse;
import com.tamada.travel.orchestrator.exception.OrderNotFoundException;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.CustomerContact;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.service.OutboxService;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import org.springframework.data.domain.PageRequest;
import com.tamada.travel.orchestrator.service.CompositeOrderService;
import com.tamada.travel.orchestrator.service.orchestration.SagaWatchdogService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.defer-datasource-initialization=false",
        "spring.sql.init.mode=never",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
        "saga.recovery.enabled=false",
        "saga.compensation.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class OrderReadPerformanceIntegrationTest {

    private static final int ORDER_COUNT = 60;
    private static final int SCAN_BATCH_SIZE = 20;

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired
    private CompositeOrderService service;

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private SagaWatchdogService watchdog;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID historyOrderId;
    private UUID flightId;
    private UUID hotelId;

    @BeforeEach
    void seedOrders() {
        for (int index = 0; index < ORDER_COUNT; index++) {
            CompositeOrder order = CompositeOrder.create();
            BookingStep flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
            BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
            if (index % 3 != 0) {
                order.setCustomerContact("+79000000000", "customer" + index + "@example.test");
            }
            order.recordOperation(null, null, "ORDER_CREATE", "NEW", null, null, null, "Created", null, null);
            order.recordOperation(flight, BookingType.FLIGHT, "BOOK", "CONFIRMED", 200, null, null,
                    "Flight confirmed", null, null);
            order.recordOperation(hotel, BookingType.HOTEL, "BOOK", "FAILED", 503, "UNAVAILABLE", "Unavailable",
                    "Hotel failed", null, null);
            entityManager.persist(order);
            if (index == 1) {
                historyOrderId = order.getId();
                flightId = flight.getId();
                hotelId = hotel.getId();
            }
        }
        entityManager.flush();
        entityManager.clear();
    }

    @Test
    void shouldReadHistoryWithoutLoadingOrderGraph() {
        Statistics statistics = statistics();
        long queryCount = 0;
        long graphEntities = 0;
        List<OrderOperationHistoryResponse> history = List.of();
        for (int sample = 0; sample < 3; sample++) {
            entityManager.clear();
            statistics.clear();
            history = service.getOrderHistory(historyOrderId);
            queryCount = Math.max(queryCount, statistics.getPrepareStatementCount());
            graphEntities = Math.max(graphEntities, loaded(statistics, CompositeOrder.class)
                    + loaded(statistics, BookingStep.class) + loaded(statistics, CustomerContact.class));
        }
        System.out.printf("[PERF] history queries=%d unrelatedEntities=%d records=%d%n", queryCount, graphEntities, history.size());

        assertEquals(3, history.size());
        assertEquals(List.of("ORDER_CREATE", "BOOK", "BOOK"), history.stream().map(OrderOperationHistoryResponse::operationType).toList());
        assertEquals(flightId, history.get(1).bookingStepId());
        assertEquals(hotelId, history.get(2).bookingStepId());
        assertEquals("UNAVAILABLE", history.get(2).errorCode());
        assertEquals("Hotel failed", history.get(2).userMessage());
        assertTrue(queryCount <= 2, "History should use at most an existence query and a history query");
        assertEquals(0, graphEntities, "History must not hydrate the order, booking steps or contact");
    }

    @Test
    void shouldReturnEmptyHistoryForExistingOrderWithoutOperations() {
        CompositeOrder order = CompositeOrder.create();
        entityManager.persist(order);
        entityManager.flush();
        UUID orderId = order.getId();
        entityManager.clear();

        assertTrue(service.getOrderHistory(orderId).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(value = OutboxStatus.class, names = {"PENDING", "FAILED", "DEAD_LETTER"})
    void shouldPersistDetachedRetryMetadataWithoutReloadingPayloads(OutboxStatus status) {
        List<OutboxMessage> messages = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            var message = new OutboxMessage("COMPOSITE_ORDER", UUID.randomUUID().toString(), "ORDER_CREATED", "x".repeat(16384));
            entityManager.persist(message);
            messages.add(message);
        }
        entityManager.flush();
        entityManager.clear();
        Instant retryAt = Instant.parse("2026-12-10T12:00:00Z");
        for (var message : messages) {
            message.scheduleRetry(retryAt, "temporary failure");
            if (status == OutboxStatus.FAILED) message.markFailed("temporary failure");
            if (status == OutboxStatus.DEAD_LETTER) message.markDeadLetter("temporary failure");
        }
        Statistics statistics = statistics();
        statistics.clear();

        outboxService.saveMessageStatuses(messages);
        entityManager.flush();
        long statements = statistics.getPrepareStatementCount();
        long hydrated = loaded(statistics, OutboxMessage.class);
        System.out.printf("[PERF] outboxRetry status=%s rows=12 statements=%d hydrated=%d%n", status, statements, hydrated);

        entityManager.clear();
        for (var message : messages) {
            OutboxMessage stored = entityManager.find(OutboxMessage.class, message.getId());
            assertEquals(status, stored.getStatus());
            assertEquals(1, stored.getRetryCount());
            assertEquals(status == OutboxStatus.PENDING ? retryAt : null, stored.getNextRetryAt());
            assertEquals(status != OutboxStatus.PENDING, stored.getProcessedAt() != null);
            assertEquals("temporary failure", stored.getLastError());
            assertEquals(message.getPayload(), stored.getPayload());
        }
        assertTrue(statements <= messages.size(), "Retry updates must avoid per-message SELECT before UPDATE");
        assertEquals(0, hydrated, "Retry persistence must not hydrate full payload entities");
    }

    @Test
    void shouldSelectOnlyReadyAggregateHeadsOnPostgresAndPreserveSlicePagination() {
        var delayed = new OutboxMessage("COMPOSITE_ORDER", "delayed-order", "FIRST", "{}");
        delayed.scheduleRetry(Instant.now().plusSeconds(3600), "retry");
        var blocked = new OutboxMessage("COMPOSITE_ORDER", "delayed-order", "SECOND", "{}");
        var first = new OutboxMessage("COMPOSITE_ORDER", "ready-order", "FIRST", "{}");
        var second = new OutboxMessage("COMPOSITE_ORDER", "ready-order", "SECOND", "{}");
        var terminal = new OutboxMessage("COMPOSITE_ORDER", "terminal-order", "FAILED", "{}");
        terminal.markFailed("failed");
        var afterTerminal = new OutboxMessage("COMPOSITE_ORDER", "terminal-order", "READY", "{}");
        var another = new OutboxMessage("COMPOSITE_ORDER", "another-order", "READY", "{}");
        for (var message : List.of(delayed, blocked, first, second, terminal, afterTerminal, another)) {
            entityManager.persist(message);
        }
        entityManager.flush();
        entityManager.clear();

        var page = outboxRepository.findReadyPendingMessages(Instant.now(), PageRequest.of(0, 2));
        var tail = outboxRepository.findReadyPendingMessages(Instant.now(), PageRequest.of(1, 2));
        assertEquals(2, page.getNumberOfElements());
        assertTrue(page.hasNext());
        assertEquals(1, tail.getNumberOfElements());
        assertTrue(!tail.hasNext());
        var ids = java.util.stream.Stream.concat(page.stream(), tail.stream()).map(OutboxMessage::getId).toList();
        assertEquals(java.util.Set.of(first.getId(), afterTerminal.getId(), another.getId()), new java.util.HashSet<>(ids));
    }

    @Test
    void shouldRejectHistoryForMissingOrder() {
        assertThrows(OrderNotFoundException.class, () -> service.getOrderHistory(UUID.randomUUID()));
    }

    @Test
    void shouldScanAllOrdersInBoundedPagesWithoutHydratingBookingSteps() {
        Instant cutoff = Instant.parse("2026-12-01T12:00:00Z");
        jdbcTemplate.update("update composite_orders set status = ?, updated_at = ?",
                "PROCESSING", java.sql.Timestamp.from(cutoff.minusSeconds(60)));
        Statistics statistics = statistics();
        long queryCount = 0;
        long orderCount = 0;
        long stepCount = 0;
        List<UUID> attempted = new ArrayList<>();
        int processed = 0;
        for (int sample = 0; sample < 3; sample++) {
            entityManager.clear();
            statistics.clear();
            attempted.clear();
            // Leave statuses unchanged: keyset pagination must visit every ID once.
            processed = watchdog.processOrdersByStatus(OrderStatus.PROCESSING, cutoff, attempted::add, "benchmark", SCAN_BATCH_SIZE);
            queryCount = Math.max(queryCount, statistics.getPrepareStatementCount());
            orderCount = Math.max(orderCount, loaded(statistics, CompositeOrder.class));
            stepCount = Math.max(stepCount, loaded(statistics, BookingStep.class));
        }
        System.out.printf("[PERF] watchdog queries=%d orders=%d steps=%d attempted=%d%n", queryCount, orderCount, stepCount, attempted.size());

        assertEquals(ORDER_COUNT, processed);
        assertEquals(ORDER_COUNT, attempted.size());
        assertEquals(ORDER_COUNT, new HashSet<>(attempted).size());
        assertEquals(4, queryCount, "Three bounded pages and one empty page should use four queries");
        assertEquals(ORDER_COUNT, orderCount, "Every order should be loaded once across bounded pages");
        assertEquals(0, stepCount, "Watchdog discovery only needs order IDs, not booking steps");
    }

    private Statistics statistics() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }

    private long loaded(Statistics statistics, Class<?> entityType) {
        return statistics.getEntityStatistics(entityType.getName()).getLoadCount();
    }
}
