package com.tamada.travel.orchestrator.service.sse;

import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OrderSseServiceTest {

    @Test
    void historyMustNeverExceedOneThousandOrders() {
        for (int i = 0; i < 1100; i++) {
            sseService.publishOrderStatus(new UUID(0, i), OrderStatus.PROCESSING);
            assertTrue(history().size() <= 1000);
        }
    }

    @Test
    void historyRetainsExactlyTheLatestFiftyEvents() {
        UUID order = UUID.randomUUID();
        for (int i = 0; i < 200; i++) {
            sseService.publishOrderStatus(order, OrderStatus.PROCESSING);
        }
        var retained = history().get(order);
        assertEquals(50, retained.size());
        long expectedSequence = 151;
        for (Object event : retained) {
            assertEquals(expectedSequence++, (long) org.springframework.test.util.ReflectionTestUtils
                    .invokeMethod(event, "sequence"));
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(10)
    @SuppressWarnings("unchecked")
    void liveFanoutMustNotHoldHistoryLock() throws Exception {
        UUID order = UUID.randomUUID();
        var emitter = org.mockito.Mockito.mock(SseEmitter.class);
        var emitterMap = (java.util.Map<UUID, java.util.List<SseEmitter>>)
                org.springframework.test.util.ReflectionTestUtils.getField(sseService, "emitters");
        emitterMap.put(order, java.util.List.of(emitter));
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            org.mockito.Mockito.doAnswer(invocation -> {
                executor.submit(() -> sseService.publishOrderStatus(UUID.randomUUID(), OrderStatus.PROCESSING))
                        .get(5, java.util.concurrent.TimeUnit.SECONDS);
                return null;
            }).when(emitter).send(org.mockito.ArgumentMatchers.any(SseEmitter.SseEventBuilder.class));
            sseService.publishOrderStatus(order, OrderStatus.PROCESSING);
        }
    }

    @Test
    void evictionMustPreserveSequencesForActiveOrders() {
        UUID active = new UUID(0, 0);
        SseEmitter emitter = sseService.subscribe(active, CompositeOrder.create());
        sseService.publishOrderStatus(active, OrderStatus.PROCESSING);
        for (int i = 1; i <= 2100; i++) {
            sseService.publishOrderStatus(new UUID(0, i), OrderStatus.PROCESSING);
        }
        sseService.publishOrderStatus(active, OrderStatus.PROCESSING);
        var sequences = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils
                .getField(sseService, "eventSequences");
        assertEquals(2L, ((java.util.concurrent.atomic.AtomicLong) sequences.get(active)).get());
        assertTrue(sequences.size() <= 1001, "Only retained histories and live orders retain sequences");
        for (int i = 2101; i <= 3101; i++) {
            sseService.publishOrderStatus(new UUID(0, i), OrderStatus.PROCESSING);
        }
        assertTrue(sequences.containsKey(active));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(sseService, "removeEmitter", active, emitter);
        assertFalse(sequences.containsKey(active), "Disconnect must release sequences absent from replay cache");
    }

    @Test
    @org.junit.jupiter.api.Timeout(15)
    void concurrentPublicationMustKeepBoundedOrderedHistory() throws Exception {
        UUID order = UUID.randomUUID();
        sseService.subscribe(order, CompositeOrder.create());
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int worker = 0; worker < 8; worker++) {
                final int workerId = worker;
                tasks.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 300; i++) {
                        sseService.publishOrderStatus(order, OrderStatus.PROCESSING);
                        sseService.publishOrderStatus(new UUID(workerId + 1, i), OrderStatus.PROCESSING);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var task : tasks) task.get();
        }
        assertTrue(history().size() <= 1000);
        for (var events : history().values()) assertTrue(events.size() <= 50);
        long previous = 0;
        for (Object event : history().get(order)) {
            long sequence = (long) org.springframework.test.util.ReflectionTestUtils.invokeMethod(event, "sequence");
            assertTrue(sequence > previous);
            previous = sequence;
        }
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<UUID, java.util.Deque<?>> history() {
        return (java.util.Map<UUID, java.util.Deque<?>>) org.springframework.test.util.ReflectionTestUtils
                .getField(sseService, "eventHistory");
    }

    private OrderSseService sseService;

    @BeforeEach
    void setUp() {
        sseService = new OrderSseService(new LocalOrderEventBroadcaster());
    }

    @Test
    void shouldSubscribeToNewOrderAndReceiveEvents() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();

        SseEmitter emitter = sseService.subscribe(orderId, order);
        assertNotNull(emitter);

        assertDoesNotThrow(() -> {
            sseService.publishOrderStatus(orderId, OrderStatus.PROCESSING);
            sseService.publishStepStatus(orderId, UUID.randomUUID(), BookingType.FLIGHT, BookingStatus.PROCESSING, null);
            sseService.publishStepStatus(orderId, UUID.randomUUID(), BookingType.FLIGHT, BookingStatus.CONFIRMED, "ext-1");
            sseService.publishOrderCompleted(orderId);
        });
    }

    @Test
    void shouldPublishStepFailureAndCancellationEvents() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        UUID failedStepId = UUID.randomUUID();
        UUID compensatedStepId = UUID.randomUUID();

        SseEmitter emitter = sseService.subscribe(orderId, order);
        assertNotNull(emitter);

        StepErrorDetailsResponse details = new StepErrorDetailsResponse(
                409,
                "Conflict",
                "Resource is unavailable",
                "/api/v1/hotel/book",
                "2026-10-18T10:00:00Z"
        );

        assertDoesNotThrow(() -> {
            sseService.publishStepFailed(
                    orderId,
                    failedStepId,
                    BookingType.HOTEL,
                    "RESOURCE_UNAVAILABLE",
                    409,
                    "Resource is unavailable",
                    "Номер в отеле недоступен на выбранные даты.",
                    details
            );

            sseService.publishStepCancelled(
                    orderId,
                    compensatedStepId,
                    BookingType.FLIGHT,
                    BookingStatus.CANCELLED,
                    "Отменено: компенсация из-за сбоя бронирования отеля",
                    "Бронирование авиабилета отменено."
            );

            sseService.publishOrderCancelled(
                    orderId,
                    "Сбой бронирования отеля: Resource is unavailable",
                    "Заказ не может быть выполнен."
            );
        });
    }

    @Test
    void shouldCompleteImmediatelyIfOrderAlreadyCompletedOrCancelled() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder completedOrder = CompositeOrder.create();
        completedOrder.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        completedOrder.startProcessing();
        completedOrder.getBookingSteps().getFirst().startProcessing();
        completedOrder.getBookingSteps().getFirst().confirm("ext-1");
        completedOrder.complete();

        SseEmitter emitter = sseService.subscribe(orderId, completedOrder);
        assertNotNull(emitter);
        assertEquals(0, sseService.getActiveConnectionCount(),
                "Terminal order subscriptions must not be retained in active emitter map");
    }

    @Test
    void shouldReplayMissedEventsWhenLastEventIdProvidedAndTrackActiveConnections() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();

        SseEmitter initial = sseService.subscribe(orderId, order);
        assertEquals(1, sseService.getActiveConnectionCount());

        sseService.publishOrderStatus(orderId, OrderStatus.PROCESSING);
        sseService.publishStepStatus(orderId, UUID.randomUUID(), BookingType.FLIGHT, BookingStatus.CONFIRMED, "ext-1");

        // Reconnect after event #1 -> receives only event #2
        SseEmitter reconnected = sseService.subscribe(orderId, order, orderId + ":1");
        assertNotNull(reconnected);
        assertEquals(2, sseService.getActiveConnectionCount());

        sseService.publishOrderCompleted(orderId);
        assertEquals(0, sseService.getActiveConnectionCount());
    }
    @Test
    @org.junit.jupiter.api.Timeout(10)
    @SuppressWarnings("unchecked")
    void shouldAtomicallyAdmitOnlyFiftiethSubscriberDuringConcurrentSubscribe() throws Exception {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        var beforeFirstAdd = new java.util.concurrent.CountDownLatch(1);
        var releaseFirstAdd = new java.util.concurrent.CountDownLatch(1);
        var pauseFirst = new java.util.concurrent.atomic.AtomicBoolean(true);
        var subscribers = new java.util.concurrent.CopyOnWriteArrayList<SseEmitter>() {
            @Override
            public boolean add(SseEmitter emitter) {
                if (pauseFirst.compareAndSet(true, false)) {
                    beforeFirstAdd.countDown();
                    try {
                        if (!releaseFirstAdd.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            throw new AssertionError("First admission was not released");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(ex);
                    }
                }
                return super.add(emitter);
            }
        };
        subscribers.addAll(java.util.stream.IntStream.range(0, 49)
                .mapToObj(i -> new SseEmitter()).toList());
        var emitterMap = (java.util.Map<UUID, java.util.List<SseEmitter>>)
                org.springframework.test.util.ReflectionTestUtils.getField(sseService, "emitters");
        emitterMap.put(orderId, subscribers);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> sseService.subscribe(orderId, order));
            assertTrue(beforeFirstAdd.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var secondStarted = new java.util.concurrent.CountDownLatch(1);
            var second = executor.submit(() -> {
                secondStarted.countDown();
                return sseService.subscribe(orderId, order);
            });
            assertTrue(secondStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
            try {
                second.get(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException expectedWhileAdmissionLocked) {
                // The first admission holds the per-order map lock until its add finishes.
            } finally {
                releaseFirstAdd.countDown();
            }
            first.get(5, java.util.concurrent.TimeUnit.SECONDS);
            second.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            releaseFirstAdd.countDown();
        }
        assertEquals(50, sseService.getActiveConnectionCount());
        assertEquals(50, subscribers.size());
    }

}
