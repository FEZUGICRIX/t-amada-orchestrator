package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.client.BookingClientRegistry;
import com.tamada.travel.orchestrator.client.OutgoingIdempotencyKeys;
import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StepExecutorTest {

    @Test
    void neverDispatchesTransferWithoutConfirmedHotel() {
        CompositeOrder order = CompositeOrder.create();
        var transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID());
        UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID();
        ReflectionTestUtils.setField(transfer, "id", stepId);
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        assertInstanceOf(StepExecutionResult.Failure.class,
                stepExecutor.executeStep(orderId, stepId, BookingType.TRANSFER, transfer.getResourceId()));
        org.mockito.Mockito.verifyNoInteractions(clientRegistry);
    }

    @Test
    void forwardsExactAddressAndOffsetTimesForTransfer() {
        CompositeOrder order = CompositeOrder.create();
        var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        hotel.startProcessing();
        hotel.confirm(UUID.randomUUID().toString());
        var transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID());
        transfer.setTransferDetails("Exact street, 42", "2026-12-12T23:50:00+03:00", "2026-12-15T10:00:00+03:00", "ROUND_TRIP");
        UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID();
        ReflectionTestUtils.setField(transfer, "id", stepId);
        transfer.startProcessing();
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(clientRegistry.book(eq(BookingType.TRANSFER), any(), anyString())).thenReturn(
                new BookingResponse(UUID.randomUUID(), stepId, "CONFIRMED", Instant.now()));
        assertInstanceOf(StepExecutionResult.Success.class,
                stepExecutor.executeStep(orderId, stepId, BookingType.TRANSFER, transfer.getResourceId()));
        var request = ArgumentCaptor.forClass(BookingRequest.class);
        verify(clientRegistry).book(eq(BookingType.TRANSFER), request.capture(), anyString());
        assertEquals("Exact street, 42", request.getValue().destinationAddress());
        assertEquals("2026-12-12T23:50:00+03:00", request.getValue().outboundTime());
        assertEquals("2026-12-15T10:00:00+03:00", request.getValue().returnTime());
    }

    private BookingClientRegistry clientRegistry;
    private CompositeOrderRepository repository;
    private TransactionTemplate transactionTemplate;
    private StepExecutor stepExecutor;

    @BeforeEach
    void setUp() {
        clientRegistry = mock(BookingClientRegistry.class);
        repository = mock(CompositeOrderRepository.class);
        transactionTemplate = mock(TransactionTemplate.class);
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        stepExecutor = new StepExecutor(clientRegistry, new StepResponseValidator(), repository, transactionTemplate);
    }

    @Test
    void shouldInvokeConfirmationHandlerWithConfirmedStepInsideTransaction() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID(), externalId = UUID.randomUUID();
        BookingStep step = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(externalId, stepId, "CONFIRMED", Instant.now()));
        boolean[] active = {false};
        org.mockito.Mockito.doAnswer(invocation -> {
            active[0] = true;
            try {
                TransactionCallback<?> callback = invocation.getArgument(0);
                return callback.doInTransaction(mock(TransactionStatus.class));
            } finally {
                active[0] = false;
            }
        }).when(transactionTemplate).execute(any());
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        var result = stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, step.getResourceId(), (loaded, confirmed) -> {
            org.junit.jupiter.api.Assertions.assertTrue(active[0]);
            org.junit.jupiter.api.Assertions.assertSame(order, loaded);
            org.junit.jupiter.api.Assertions.assertSame(step, confirmed);
            assertEquals(BookingStatus.CONFIRMED, confirmed.getStatus());
            assertEquals(externalId.toString(), confirmed.getExternalId());
            calls.incrementAndGet();
        });

        assertInstanceOf(StepExecutionResult.Success.class, result);
        assertEquals(1, calls.get());
        verify(transactionTemplate, org.mockito.Mockito.times(2)).execute(any());
    }

    @Test
    void shouldRollBackConfirmationTransactionWhenHistoryHandlerFails() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID();
        BookingStep step = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(UUID.randomUUID(), stepId, "CONFIRMED", Instant.now()));
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var status = mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(status);
        var executor = new StepExecutor(clientRegistry, new StepResponseValidator(), repository,
                new TransactionTemplate(manager));
        var error = new IllegalStateException("History write failed");

        var thrown = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> executor.executeStep(orderId, stepId, BookingType.HOTEL, step.getResourceId(),
                        (loaded, confirmed) -> { throw error; }));

        org.junit.jupiter.api.Assertions.assertSame(error, thrown);
        verify(manager).commit(status);
        verify(manager).rollback(status);
    }

    @Test
    void shouldNotInvokeConfirmationHandlerForPriceChangeOrFailure() {
        for (boolean priceChange : new boolean[]{true, false}) {
            CompositeOrder order = CompositeOrder.create();
            UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID();
            BookingStep step = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
            ReflectionTestUtils.setField(step, "id", stepId);
            step.startProcessing();
            when(repository.findById(orderId)).thenReturn(Optional.of(order));
            when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                    .thenReturn(new BookingResponse(UUID.randomUUID(), stepId,
                            priceChange ? "PRICE_CHANGED" : "INVALID", Instant.now(), new BigDecimal("20"), priceChange));

            var result = stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, step.getResourceId(),
                    (loaded, confirmed) -> org.junit.jupiter.api.Assertions.fail("Confirmation callback must not run"));

            if (priceChange) {
                assertInstanceOf(StepExecutionResult.PriceChanged.class, result);
            } else {
                assertInstanceOf(StepExecutionResult.Failure.class, result);
            }
        }
    }

    @Test
    void shouldRetainAllExternalHotelIds() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        BookingStep step = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(null, stepId, "CONFIRMED", Instant.now(), null, null,
                        java.util.List.of(first, second)));
        assertInstanceOf(StepExecutionResult.Success.class,
                stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, step.getResourceId()));
        assertEquals(java.util.List.of(first.toString(), second.toString()), step.getExternalIds());
    }

    @Test
    void shouldNotCallSupplierWhenOrderCannotBeLoaded() {
        UUID orderId = UUID.randomUUID();
        when(repository.findById(orderId)).thenReturn(Optional.empty());
        assertInstanceOf(StepExecutionResult.Failure.class,
                stepExecutor.executeStep(orderId, UUID.randomUUID(), BookingType.HOTEL, UUID.randomUUID()));
        org.mockito.Mockito.verifyNoInteractions(clientRegistry);
    }

    @Test
    void shouldForwardSelectedHotelRoomVariantDetailsInBookingRequest() {
        UUID orderId = UUID.randomUUID();
        UUID hotelResourceId = UUID.randomUUID();
        UUID catalogRoomId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        UUID externalBookingId = UUID.randomUUID();

        CompositeOrder order = CompositeOrder.create();
        ReflectionTestUtils.setField(order, "id", orderId);
        BookingStep hotelStep = order.addBookingStep(BookingType.HOTEL, hotelResourceId, new BigDecimal("29000.00"));
        ReflectionTestUtils.setField(hotelStep, "id", stepId);
        hotelStep.setStayDates("2026-12-10", "2026-12-15");
        hotelStep.addRoom(
                catalogRoomId,
                "var-deluxe-hb-flex",
                "Deluxe",
                "Полупансион гибкий",
                "HB",
                new BigDecimal("14500.00"),
                2,
                "Бесплатная отмена за 48 часов до заезда",
                "Заезд с 14:00, выезд до 12:00"
        );
        hotelStep.startProcessing();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(externalBookingId, stepId, "CONFIRMED", Instant.now()));

        StepExecutionResult result = stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, hotelResourceId);

        assertInstanceOf(StepExecutionResult.Success.class, result);
        assertEquals(BookingStatus.CONFIRMED, hotelStep.getStatus());

        ArgumentCaptor<BookingRequest> requestCaptor = ArgumentCaptor.forClass(BookingRequest.class);
        verify(clientRegistry).book(eq(BookingType.HOTEL), requestCaptor.capture(), eq(OutgoingIdempotencyKeys.forBooking(stepId, hotelResourceId, 0)));

        BookingRequest sentRequest = requestCaptor.getValue();
        assertEquals(hotelResourceId, sentRequest.resourceId());
        assertEquals(stepId, sentRequest.bookingReference());
        assertEquals(new BigDecimal("29000.00"), sentRequest.price());
        assertEquals("2026-12-10", sentRequest.checkIn());
        assertEquals("2026-12-15", sentRequest.checkOut());
        assertNotNull(sentRequest.rooms());
        assertEquals(1, sentRequest.rooms().size());

        BookingRequest.RoomDetail room = sentRequest.rooms().get(0);
        assertEquals(catalogRoomId, room.roomId());
        assertEquals("var-deluxe-hb-flex", room.variantId());
        assertEquals("Deluxe", room.category());
        assertEquals("Полупансион гибкий", room.tariff());
        assertEquals("HB", room.mealType());
        assertEquals(new BigDecimal("14500.00"), room.price());
        assertEquals(2, room.quantity());
        assertEquals("Бесплатная отмена за 48 часов до заезда", room.cancellationPolicy());
        assertEquals("Заезд с 14:00, выезд до 12:00", room.stayConditions());
    }

    @Test
    void shouldPassSeatsCountExcludingInfantsAndPassengersInBookingRequest() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        UUID resourceId = UUID.randomUUID();
        BookingStep step = order.addBookingStep(BookingType.FLIGHT, resourceId, new BigDecimal("15000.00"));
        UUID stepId = UUID.randomUUID();
        ReflectionTestUtils.setField(order, "id", orderId);
        ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();

        order.addPassenger(PassengerType.ADULT, "Иван", "Иванов", LocalDate.of(1990, 5, 15), "Россия", "Паспорт РФ", "4510 123456");
        order.addPassenger(PassengerType.CHILD, "Анна", "Иванова", LocalDate.of(2016, 8, 20), "Россия", "Свидетельство о рождении", "II-АБ 654321");
        order.addPassenger(PassengerType.INFANT, "Михаил", "Иванов", LocalDate.of(2025, 1, 10), "Россия", "Свидетельство о рождении", "III-ВГ 789012");

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        UUID externalId = UUID.randomUUID();
        when(clientRegistry.book(eq(BookingType.FLIGHT), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(externalId, stepId, "CONFIRMED", Instant.now()));

        StepExecutionResult result = stepExecutor.executeStep(orderId, stepId, BookingType.FLIGHT, resourceId);

        assertInstanceOf(StepExecutionResult.Success.class, result);

        ArgumentCaptor<BookingRequest> requestCaptor = ArgumentCaptor.forClass(BookingRequest.class);
        verify(clientRegistry).book(eq(BookingType.FLIGHT), requestCaptor.capture(), anyString());

        BookingRequest sent = requestCaptor.getValue();
        assertEquals(resourceId, sent.resourceId());
        assertEquals(stepId, sent.bookingReference());
        assertEquals(2, sent.seatsCount());
        assertEquals(1, sent.adultsCount());
        assertEquals(1, sent.childrenCount());
        assertEquals(1, sent.infantsCount());
    }

    @Test
    void shouldLeaveSeatsCountAndCategoryCountsNullWhenOrderHasNoPassengers() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        UUID resourceId = UUID.randomUUID();
        BookingStep step = order.addBookingStep(BookingType.HOTEL, resourceId, new BigDecimal("10000.00"));
        UUID stepId = UUID.randomUUID();
        ReflectionTestUtils.setField(order, "id", orderId);
        ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        UUID externalId = UUID.randomUUID();
        when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(externalId, stepId, "CONFIRMED", Instant.now()));

        StepExecutionResult result = stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, resourceId);

        assertInstanceOf(StepExecutionResult.Success.class, result);

        ArgumentCaptor<BookingRequest> requestCaptor = ArgumentCaptor.forClass(BookingRequest.class);
        verify(clientRegistry).book(eq(BookingType.HOTEL), requestCaptor.capture(), anyString());

        BookingRequest sent = requestCaptor.getValue();
        assertNull(sent.seatsCount());
        assertNull(sent.adultsCount());
        assertNull(sent.childrenCount());
        assertNull(sent.infantsCount());
    }

    @Test
    void shouldForwardInsurancePlanDurationAndReturnPriceChangedWhenSupplierChangesPrice() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        UUID resourceId = UUID.randomUUID();
        BookingStep step = order.addBookingStep(BookingType.INSURANCE, resourceId, new BigDecimal("900.00"));
        step.setInsuranceDetails(com.tamada.travel.orchestrator.model.InsurancePlan.BASIC, 6);
        UUID stepId = UUID.randomUUID();
        ReflectionTestUtils.setField(order, "id", orderId);
        ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        UUID externalId = UUID.randomUUID();
        when(clientRegistry.book(eq(BookingType.INSURANCE), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(externalId, stepId, "CONFIRMED", Instant.now(), new BigDecimal("1080.00")));

        StepExecutionResult result = stepExecutor.executeStep(orderId, stepId, BookingType.INSURANCE, resourceId);

        StepExecutionResult.PriceChanged priceChanged = assertInstanceOf(StepExecutionResult.PriceChanged.class, result);
        assertEquals(externalId, priceChanged.externalBookingId());
        assertEquals(new BigDecimal("900.00"), priceChanged.expectedPrice());
        assertEquals(new BigDecimal("1080.00"), priceChanged.actualPrice());
        assertEquals(BookingStatus.AWAITING_PRICE_CONFIRMATION, step.getStatus());
        assertEquals(new BigDecimal("1080.00"), step.getProposedPrice());

        ArgumentCaptor<BookingRequest> requestCaptor = ArgumentCaptor.forClass(BookingRequest.class);
        verify(clientRegistry).book(eq(BookingType.INSURANCE), requestCaptor.capture(), anyString());
        assertEquals("BASIC", requestCaptor.getValue().insurancePlan());
        assertEquals(6, requestCaptor.getValue().durationDays());
    }

    @Test
    void shouldRotateOutgoingIdempotencyKeyWhenResourceIsReplaced() {
        CompositeOrder order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        UUID originalResourceId = UUID.randomUUID();
        UUID replacementResourceId = UUID.randomUUID();
        BookingStep hotelStep = order.addBookingStep(BookingType.HOTEL, originalResourceId, new BigDecimal("10000.00"));
        UUID stepId = UUID.randomUUID();
        ReflectionTestUtils.setField(order, "id", orderId);
        ReflectionTestUtils.setField(hotelStep, "id", stepId);
        hotelStep.startProcessing();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(clientRegistry.book(eq(BookingType.HOTEL), any(BookingRequest.class), anyString()))
                .thenReturn(new BookingResponse(UUID.randomUUID(), stepId, "CONFIRMED", Instant.now()));

        stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, originalResourceId);

        hotelStep.startCancelling();
        hotelStep.cancel();
        hotelStep.replace(replacementResourceId, new BigDecimal("12000.00"));
        hotelStep.startProcessing();

        stepExecutor.executeStep(orderId, stepId, BookingType.HOTEL, replacementResourceId);

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(clientRegistry, org.mockito.Mockito.times(2))
                .book(eq(BookingType.HOTEL), any(BookingRequest.class), keyCaptor.capture());

        String firstKey = keyCaptor.getAllValues().get(0);
        String secondKey = keyCaptor.getAllValues().get(1);
        assertEquals(OutgoingIdempotencyKeys.forBooking(stepId, originalResourceId, 0), firstKey);
        assertEquals(OutgoingIdempotencyKeys.forBooking(stepId, replacementResourceId, 1), secondKey);
        assertNotEquals(firstKey, secondKey);
    }
}
