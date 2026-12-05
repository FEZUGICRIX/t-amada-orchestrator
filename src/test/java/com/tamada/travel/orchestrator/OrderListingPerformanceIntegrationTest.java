package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.dto.OrderResponse;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.service.CompositeOrderService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.defer-datasource-initialization=false",
        "spring.sql.init.mode=never",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.query.fail_on_pagination_over_collection_fetch=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF",
        "saga.recovery.enabled=false",
        "saga.compensation.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class OrderListingPerformanceIntegrationTest {

    private static final int ORDER_COUNT = 60;
    private static final int BATCH_SIZE = 25;

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired
    private CompositeOrderService service;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private final Map<UUID, String> expectedEmails = new HashMap<>();

    @BeforeEach
    void seedOrders() {
        for (int index = 0; index < ORDER_COUNT; index++) {
            CompositeOrder order = CompositeOrder.create();
            order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("100.00"));
            var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("200.00"));
            hotel.setStayDates("2026-12-10", "2026-12-15");
            hotel.addRoom("Standard", "Basic", new BigDecimal("200.00"), null);
            order.addPassenger(PassengerType.ADULT, "Test", "Passenger", LocalDate.of(1990, 1, 1),
                    "RU", "Passport", "TEST1234");
            if (index % 3 != 0) {
                order.setCustomerContact("+79000000000", "customer" + index + "@example.test");
            }
            order.recordOperation(null, null, "ORDER_CREATE", "NEW", null, null, null,
                    "Created", null, null);
            entityManager.persist(order);
            expectedEmails.put(order.getId(), index % 3 == 0 ? null : "customer" + index + "@example.test");
        }
        entityManager.flush();
        entityManager.clear();
    }

    @ParameterizedTest(name = "filtered={0}, pageSize={1}")
    @CsvSource({"false,10", "false,20", "false,50", "true,10", "true,20", "true,50"})
    void shouldLoadCompleteOrderPageWithinQueryBudget(boolean filtered, int pageSize) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        var pageable = PageRequest.of(0, pageSize, Sort.by("createdAt", "id"));
        OrderStatus status = filtered ? OrderStatus.NEW : null;
        List<Long> elapsedNanos = new ArrayList<>();
        long queryCount = 0;
        Page<OrderResponse> page = null;

        // Every sample starts with a cold persistence context; warm-up is excluded from timings.
        for (int sample = 0; sample < 5; sample++) {
            entityManager.clear();
            statistics.clear();
            long start = System.nanoTime();
            page = service.getOrders(status, pageable);
            long elapsed = System.nanoTime() - start;
            if (sample >= 2) {
                elapsedNanos.add(elapsed);
            }
            queryCount = Math.max(queryCount, statistics.getPrepareStatementCount());
        }
        elapsedNanos.sort(Comparator.naturalOrder());
        double medianMillis = elapsedNanos.get(1) / 1_000_000.0;
        int collectionBatches = (pageSize + BATCH_SIZE - 1) / BATCH_SIZE;
        int roomBatches = (2 * pageSize + BATCH_SIZE - 1) / BATCH_SIZE;
        // Root query + count + batches for steps, passengers, history and step rooms.
        int queryBudget = 2 + 3 * collectionBatches + roomBatches;
        System.out.printf(java.util.Locale.ROOT,
                "[PERF] filtered=%s pageSize=%d queries=%d budget=%d medianMs=%.3f%n",
                filtered, pageSize, queryCount, queryBudget, medianMillis);

        assertEquals(ORDER_COUNT, page.getTotalElements());
        assertEquals(pageSize, page.getNumberOfElements());
        assertEquals(pageSize, page.stream().map(OrderResponse::id).distinct().count());
        for (OrderResponse order : page) {
            assertEquals(2, order.bookingSteps().size());
            assertEquals(1, order.passengers().size());
            assertEquals(1, order.operationHistory().size());
            assertEquals(new BigDecimal("302.01"), order.totalPrice());
            var hotel = order.bookingSteps().stream().filter(step -> step.type() == BookingType.HOTEL).findFirst().orElseThrow();
            assertEquals(1, hotel.rooms().size());
            String expectedEmail = expectedEmails.get(order.id());
            assertEquals(expectedEmail, order.customerContact() != null ? order.customerContact().email() : null);
        }
        assertTrue(queryCount <= queryBudget,
                "Listing page of " + pageSize + " orders used " + queryCount + " statements; budget=" + queryBudget);
    }
}
