package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.dto.outbox.OrderCreatedOutboxPayload;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Mock
    private OutboxRepository outboxRepository;

    private JsonMapper jsonMapper;
    private OutboxService outboxService;

    @BeforeEach
    void setUp() {
        jsonMapper = JsonMapper.builder().build();
        outboxService = new OutboxService(outboxRepository, jsonMapper, null, null, FIXED_CLOCK);
    }

    @Test
    void shouldSaveOrderCreatedEventWithFullGroupAndOptions() throws Exception {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        ReflectionTestUtils.setField(order, "id", orderId);

        UUID flightOutId = UUID.randomUUID();
        UUID flightReturnId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID insuranceId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();

        order.addBookingStep(BookingType.FLIGHT, flightOutId, new BigDecimal("10000.00"));
        order.addBookingStep(BookingType.FLIGHT, flightReturnId, new BigDecimal("10000.00"));
        order.addBookingStep(BookingType.HOTEL, hotelId, new BigDecimal("5000.00"));
        order.addBookingStep(BookingType.INSURANCE, insuranceId, new BigDecimal("1000.00"));
        order.addBookingStep(BookingType.TRANSFER, transferId, new BigDecimal("2000.00"));

        order.addPassenger(
                PassengerType.ADULT,
                "Иван",
                "Иванов",
                LocalDate.of(1985, 3, 10),
                "Россия",
                "Паспорт РФ",
                "4511 123456"
        );
        order.addPassenger(
                PassengerType.CHILD,
                "Ольга",
                "Иванова",
                LocalDate.of(2016, 7, 22),
                "Россия",
                "Свидетельство о рождении",
                "I-АА 987654"
        );
        order.addPassenger(
                PassengerType.INFANT,
                "Петр",
                "Иванов",
                LocalDate.of(2024, 2, 1),
                "Россия",
                "Свидетельство о рождении",
                "II-ББ 555444"
        );

        order.setCustomerContact("+79998887766", "ivanov@example.com");

        when(outboxRepository.save(any(OutboxMessage.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OutboxMessage result = outboxService.saveOrderCreatedEvent(order);

        assertNotNull(result);
        assertEquals("COMPOSITE_ORDER", result.getAggregateType());
        assertEquals(orderId.toString(), result.getAggregateId());
        assertEquals("ORDER_CREATED", result.getEventType());
        assertEquals(OutboxStatus.PENDING, result.getStatus());

        ArgumentCaptor<OutboxMessage> captor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(outboxRepository).save(captor.capture());

        OutboxMessage saved = captor.getValue();
        OrderCreatedOutboxPayload payload = jsonMapper.readValue(
                saved.getPayload(),
                OrderCreatedOutboxPayload.class
        );

        assertEquals(orderId, payload.orderId());
        assertEquals(new BigDecimal("28000.00"), payload.basePrice());
        assertEquals(new BigDecimal("187.60"), payload.serviceFee());
        assertEquals(new BigDecimal("28187.60"), payload.totalPrice());
        assertNotNull(payload.customerContact());
        assertEquals("+79998887766", payload.customerContact().phone());
        assertEquals("ivanov@example.com", payload.customerContact().email());

        // Verify group composition
        assertEquals(3, payload.groupComposition().totalPassengers());
        assertEquals(1, payload.groupComposition().adultsCount());
        assertEquals(1, payload.groupComposition().childrenCount());
        assertEquals(1, payload.groupComposition().infantsCount());
        assertEquals(3, payload.groupComposition().passengers().size());

        // Verify options
        assertEquals(5, payload.selectedOptions().size());
        assertEquals(BookingType.FLIGHT, payload.selectedOptions().get(0).type());
        assertEquals(flightOutId, payload.selectedOptions().get(0).resourceId());
        assertEquals(new BigDecimal("10000.00"), payload.selectedOptions().get(0).price());
        assertEquals(BookingType.FLIGHT, payload.selectedOptions().get(1).type());
        assertEquals(flightReturnId, payload.selectedOptions().get(1).resourceId());
        assertEquals(BookingType.HOTEL, payload.selectedOptions().get(2).type());
        assertEquals(BookingType.INSURANCE, payload.selectedOptions().get(3).type());
        assertEquals(BookingType.TRANSFER, payload.selectedOptions().get(4).type());
    }

    @Test
    void shouldSaveOrderCreatedEventWithHotelRooms() throws Exception {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        ReflectionTestUtils.setField(order, "id", orderId);

        UUID hotelId = UUID.randomUUID();
        UUID catalogRoomId = UUID.randomUUID();
        var step = order.addBookingStep(BookingType.HOTEL, hotelId, BigDecimal.ZERO);
        step.setStayDates("2026-12-10", "2026-12-15");
        step.addRoom(
                catalogRoomId,
                "var-luxe-bb",
                "Люкс",
                "С завтраком",
                "BB",
                new BigDecimal("12000.00"),
                2,
                "Бесплатная отмена за 24 часа",
                "Завтрак включен"
        );
        step.addRoom("Стандарт", "Базовый", new BigDecimal("7000.00"), "Без отмены");
        step.recalculatePriceFromRooms();
        order.recalculatePricing();

        when(outboxRepository.save(any(OutboxMessage.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OutboxMessage result = outboxService.saveOrderCreatedEvent(order);
        assertNotNull(result);

        OrderCreatedOutboxPayload payload = jsonMapper.readValue(
                result.getPayload(),
                OrderCreatedOutboxPayload.class
        );

        assertEquals(1, payload.selectedOptions().size());
        var hotelOption = payload.selectedOptions().get(0);
        assertEquals(BookingType.HOTEL, hotelOption.type());
        assertEquals(new BigDecimal("31000.00"), hotelOption.price());
        assertEquals(3, hotelOption.roomsCount());
        assertEquals("2026-12-10", hotelOption.checkIn());
        assertEquals("2026-12-15", hotelOption.checkOut());
        assertNotNull(hotelOption.rooms());
        assertEquals(2, hotelOption.rooms().size());

        assertEquals(catalogRoomId, hotelOption.rooms().get(0).roomId());
        assertEquals("var-luxe-bb", hotelOption.rooms().get(0).variantId());
        assertEquals("Люкс", hotelOption.rooms().get(0).category());
        assertEquals("С завтраком", hotelOption.rooms().get(0).tariff());
        assertEquals("BB", hotelOption.rooms().get(0).mealType());
        assertEquals(new BigDecimal("12000.00"), hotelOption.rooms().get(0).price());
        assertEquals(2, hotelOption.rooms().get(0).quantity());
        assertEquals("Бесплатная отмена за 24 часа", hotelOption.rooms().get(0).cancellationPolicy());
        assertEquals("Завтрак включен", hotelOption.rooms().get(0).stayConditions());

        assertEquals("Стандарт", hotelOption.rooms().get(1).category());
        assertEquals("Базовый", hotelOption.rooms().get(1).tariff());
        assertEquals(new BigDecimal("7000.00"), hotelOption.rooms().get(1).price());
        assertEquals(1, hotelOption.rooms().get(1).quantity());
        assertEquals("Без отмены", hotelOption.rooms().get(1).stayConditions());
    }

    @Test
    void shouldPreserveHotelCountWhenRoomPayloadMappingFails() throws Exception {
        CompositeOrder order = CompositeOrder.create();
        ReflectionTestUtils.setField(order, "id", UUID.randomUUID());
        var step = spy(order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.ZERO));
        step.setStayDates("2026-12-10", "2026-12-15");
        var room = mock(com.tamada.travel.orchestrator.model.HotelRoom.class);
        when(room.getId()).thenThrow(new IllegalStateException("detached room"));
        doReturn(List.of(room)).when(step).getRooms();
        doReturn(3).when(step).getRoomsCount();
        ReflectionTestUtils.setField(order, "bookingSteps", List.of(step));
        when(outboxRepository.save(any(OutboxMessage.class))).thenAnswer(invocation -> invocation.getArgument(0));

        OutboxMessage result = outboxService.saveOrderCreatedEvent(order);
        var payload = jsonMapper.readValue(result.getPayload(), OrderCreatedOutboxPayload.class);

        var hotel = payload.selectedOptions().getFirst();
        assertEquals(3, hotel.roomsCount());
        assertNull(hotel.rooms());
        assertEquals("2026-12-10", hotel.checkIn());
        assertEquals("2026-12-15", hotel.checkOut());
    }

    @Test
    void shouldFetchPendingBatchUsingClockAndPageRequest() {
        OutboxMessage msg = createOutboxMessage(UUID.randomUUID(), "order-1", "ORDER_CREATED");
        SliceImpl<OutboxMessage> expectedSlice = new SliceImpl<>(List.of(msg), PageRequest.of(0, 5), true);
        when(outboxRepository.findReadyPendingMessages(FIXED_NOW, PageRequest.of(0, 5)))
                .thenReturn(expectedSlice);

        Slice<OutboxMessage> result = outboxService.fetchPendingBatch(5);

        assertEquals(1, result.getNumberOfElements());
        assertTrue(result.hasNext());
        verify(outboxRepository).findReadyPendingMessages(FIXED_NOW, PageRequest.of(0, 5));
    }

    @Test
    void shouldReturnEmptySliceWhenRepositoryReturnsNull() {
        when(outboxRepository.findReadyPendingMessages(FIXED_NOW, PageRequest.of(0, 10)))
                .thenReturn(null);

        Slice<OutboxMessage> result = outboxService.fetchPendingBatch(10);

        assertNotNull(result);
        assertFalse(result.hasContent());
        assertFalse(result.hasNext());
    }

    @Test
    void shouldBatchUpdateSentMessagesAndSaveNonSentMessagesIndividually() {
        UUID sentId1 = UUID.randomUUID();
        UUID sentId2 = UUID.randomUUID();
        UUID failedId = UUID.randomUUID();

        OutboxMessage sent1 = createOutboxMessage(sentId1, "order-1", "ORDER_CREATED");
        sent1.markSent();
        OutboxMessage sent2 = createOutboxMessage(sentId2, "order-2", "ORDER_COMPLETED");
        sent2.markSent();
        OutboxMessage failed = createOutboxMessage(failedId, "order-3", "ORDER_FAILED");
        failed.markFailed("Kafka timeout");

        outboxService.saveMessageStatuses(List.of(sent1, sent2, failed));

        verify(outboxRepository).updateStatusByIds(
                eq(List.of(sentId1, sentId2)),
                eq(OutboxStatus.SENT),
                eq(sent1.getProcessedAt())
        );
        verify(outboxRepository).saveAll(List.of(failed));
    }

    @Test
    void shouldFallbackToSaveAllForMessagesWithoutId() {
        OutboxMessage transientMessage = new OutboxMessage("COMPOSITE_ORDER", "order-123", "ORDER_CREATED", "{}");
        transientMessage.markFailed("KafkaTemplate is not configured");

        outboxService.saveMessageStatus(transientMessage);

        verify(outboxRepository).saveAll(List.of(transientMessage));
        verify(outboxRepository, never()).updateStatusByIds(any(Collection.class), any(), any());
    }

    @Test
    void shouldUseFirstNonNullSentTimestampAndSaveTransientSentAfterBatchUpdate() {
        OutboxMessage first = createOutboxMessage(UUID.randomUUID(), "order-1", "ORDER_CREATED");
        OutboxMessage second = createOutboxMessage(UUID.randomUUID(), "order-2", "ORDER_CREATED");
        OutboxMessage third = createOutboxMessage(UUID.randomUUID(), "order-3", "ORDER_CREATED");
        first.markSent();
        second.markSent();
        third.markSent();
        ReflectionTestUtils.setField(first, "processedAt", null);
        ReflectionTestUtils.setField(second, "processedAt", FIXED_NOW.minusSeconds(30));
        ReflectionTestUtils.setField(third, "processedAt", FIXED_NOW);
        OutboxMessage transientSent = new OutboxMessage("COMPOSITE_ORDER", "order-4", "ORDER_CREATED", "{}");
        transientSent.markSent();

        outboxService.saveMessageStatuses(List.of(first, transientSent, second, third));

        var ordered = inOrder(outboxRepository);
        ordered.verify(outboxRepository).updateStatusByIds(
                List.of(first.getId(), second.getId(), third.getId()), OutboxStatus.SENT, FIXED_NOW.minusSeconds(30));
        ordered.verify(outboxRepository).saveAll(List.of(transientSent));
    }

    @Test
    void shouldUseClockWhenSentMessagesHaveNoProcessedTimestamp() {
        OutboxMessage sent = createOutboxMessage(UUID.randomUUID(), "order-1", "ORDER_CREATED");
        sent.markSent();
        ReflectionTestUtils.setField(sent, "processedAt", null);

        outboxService.saveMessageStatuses(List.of(sent));

        verify(outboxRepository).updateStatusByIds(List.of(sent.getId()), OutboxStatus.SENT, FIXED_NOW);
        verify(outboxRepository, never()).saveAll(any());
    }

    @Test
    void shouldExecuteStatusSaveInsideTransactionTemplateWhenProvided() {
        TransactionTemplate txTemplate = spy(new TransactionTemplate(new NoOpTransactionManager()));
        OutboxService txOutboxService = new OutboxService(outboxRepository, jsonMapper, txTemplate, null, FIXED_CLOCK);

        OutboxMessage sent = createOutboxMessage(UUID.randomUUID(), "order-1", "ORDER_CREATED");
        sent.markSent();

        txOutboxService.saveMessageStatus(sent);

        verify(txTemplate).executeWithoutResult(any());
        verify(outboxRepository).updateStatusByIds(eq(List.of(sent.getId())), eq(OutboxStatus.SENT), any(Instant.class));
    }

    @Test
    void shouldIgnoreNullOrEmptyMessageListsWhenSavingStatuses() {
        outboxService.saveMessageStatus(null);
        outboxService.saveMessageStatuses(null);
        outboxService.saveMessageStatuses(List.of());

        verifyNoInteractions(outboxRepository);
    }

    @Test
    void shouldRegisterBacklogGaugeAndCountPendingMessages() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        SagaMetrics sagaMetrics = new SagaMetrics(meterRegistry);
        when(outboxRepository.countByStatus(OutboxStatus.PENDING)).thenReturn(42L);

        OutboxService metricOutboxService = new OutboxService(outboxRepository, jsonMapper, null, sagaMetrics, FIXED_CLOCK);

        assertEquals(42L, metricOutboxService.countPendingMessages());

        Gauge gauge = meterRegistry.find("orchestrator.outbox.pending.backlog").gauge();
        assertNotNull(gauge);
        assertEquals(42.0, gauge.value());
        verify(outboxRepository, times(2)).countByStatus(OutboxStatus.PENDING);
    }

    private OutboxMessage createOutboxMessage(UUID id, String aggregateId, String eventType) {
        OutboxMessage message = new OutboxMessage("COMPOSITE_ORDER", aggregateId, eventType, "{}");
        ReflectionTestUtils.setField(message, "id", id);
        return message;
    }

    private static class NoOpTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }
    @Test
    void shouldGroupKnownCreationDatesAndKeepFirstTimestampAcrossAllGroups() {
        OutboxMessage first = createOutboxMessage(UUID.randomUUID(), "order-1", "ORDER_CREATED");
        OutboxMessage second = createOutboxMessage(UUID.randomUUID(), "order-2", "ORDER_CREATED");
        first.markSent();
        second.markSent();
        Instant firstDay = Instant.parse("2026-11-27T00:00:00Z");
        Instant secondDay = Instant.parse("2026-11-28T00:00:00Z");
        ReflectionTestUtils.setField(first, "createdAt", firstDay.plusSeconds(600));
        ReflectionTestUtils.setField(second, "createdAt", secondDay.plusSeconds(600));
        ReflectionTestUtils.setField(first, "processedAt", FIXED_NOW.minusSeconds(30));
        ReflectionTestUtils.setField(second, "processedAt", FIXED_NOW);

        outboxService.saveMessageStatuses(List.of(first, second));

        verify(outboxRepository).updateStatusByIdsAndCreatedAtRange(List.of(first.getId()), OutboxStatus.SENT,
                FIXED_NOW.minusSeconds(30), firstDay, secondDay);
        verify(outboxRepository).updateStatusByIdsAndCreatedAtRange(List.of(second.getId()), OutboxStatus.SENT,
                FIXED_NOW.minusSeconds(30), secondDay, secondDay.plusSeconds(86400));
        verify(outboxRepository, never()).updateStatusByIds(any(), any(), any());
    }

}
