package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.dto.BookingStepResponse;
import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.dto.CustomerContactRequest;
import com.tamada.travel.orchestrator.dto.HotelRoomRequest;
import com.tamada.travel.orchestrator.dto.OrderResponse;
import com.tamada.travel.orchestrator.dto.PassengerRequest;
import com.tamada.travel.orchestrator.dto.ReplaceHotelRequest;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.exception.OrderNotFoundException;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.FlightDirection;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.mapper.OrderMapper;
import com.tamada.travel.orchestrator.service.orchestration.SagaCompensator;
import com.tamada.travel.orchestrator.service.orchestration.SagaExecutionLock;
import com.tamada.travel.orchestrator.service.orchestration.SagaLock;
import com.tamada.travel.orchestrator.service.validation.OrderValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.SyncTaskExecutor;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CompositeOrderServiceTest {

    @Mock
    private CompositeOrderRepository repository;

    @Mock
    private BookingOrchestrationService orchestrationService;

    @Mock
    private OutboxService outboxService;

    @Mock
    private SagaCompensator compensator;

    @Spy
    private OrderValidator validator = new OrderValidator();

    @Spy
    private OrderMapper orderMapper = new OrderMapper(JsonMapper.builder().build());

    @Spy
    private Executor sagaTaskExecutor = new SyncTaskExecutor();

    @Spy
    private SagaLock sagaLock = new SagaExecutionLock();

    @InjectMocks
    private CompositeOrderService service;

    @Test
    void cancellingHotelCancelsDependentPendingTransfer() {
        CompositeOrder order = CompositeOrder.create();
        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), BigDecimal.TEN);
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
        BookingStep transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        UUID orderId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", hotelId);
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "id", UUID.randomUUID());
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        service.cancelStep(orderId, hotelId);
        assertEquals(BookingStatus.CANCELLED, transfer.getStatus());
        assertEquals(BookingStatus.CANCELLED, hotel.getStatus());
    }

    @Test
    void transferCompensationFailurePreventsHotelCancellation() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
        BookingStep transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        UUID orderId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", hotelId);
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "id", transferId);
        transfer.startProcessing();
        transfer.confirm("transfer-booking");
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        doThrow(new IllegalStateException("supplier unavailable")).when(compensator)
                .compensateSingleStep(eq(orderId), eq(transferId), any(), any());
        assertThrows(IllegalStateException.class, () -> service.cancelStep(orderId, hotelId));
        assertEquals(BookingStatus.PENDING, hotel.getStatus());
    }

    @Test
    void replacingHotelCompensatesAndRebooksConfirmedTransfer() {
        var transactionManager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "transactionTemplate",
                new org.springframework.transaction.support.TransactionTemplate(transactionManager));
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
        BookingStep transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        UUID orderId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", hotelId);
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "id", transferId);
        transfer.startProcessing();
        transfer.confirm("old-transfer-booking");
        int epoch = transfer.getIdempotencyEpoch();
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        doAnswer(i -> { transfer.startCancelling(); transfer.cancel(); return null; })
                .when(compensator).compensateSingleStep(eq(orderId), eq(transferId), any(), any());

        UUID replacement = UUID.randomUUID();
        service.replaceStep(orderId, hotelId, validHotelStep(replacement, BigDecimal.TEN));

        assertEquals(replacement, hotel.getResourceId());
        assertEquals(BookingStatus.PENDING, transfer.getStatus());
        assertNull(transfer.getExternalId());
        assertEquals(epoch + 1, transfer.getIdempotencyEpoch());
    }

    @Test
    void hotelCompensationFailurePreservesHotelAndTransferSelection() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
        BookingStep transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        UUID orderId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", hotelId);
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "id", transferId);
        transfer.startProcessing();
        transfer.confirm("old-transfer-booking");
        hotel.startProcessing();
        hotel.confirm("old-hotel-booking");
        UUID oldHotel = hotel.getResourceId();
        int epoch = transfer.getIdempotencyEpoch();
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        doAnswer(i -> { transfer.startCancelling(); transfer.cancel(); return null; })
                .when(compensator).compensateSingleStep(eq(orderId), eq(transferId), any(), any());

        doThrow(new IllegalStateException("hotel cancellation failed")).when(compensator)
                .compensateSingleStep(eq(orderId), eq(hotelId), any(), any());
        UUID replacement = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () ->
                service.replaceStep(orderId, hotelId, validHotelStep(replacement, BigDecimal.TEN)));

        assertEquals(oldHotel, hotel.getResourceId());
        assertEquals(BookingStatus.CONFIRMED, hotel.getStatus());
        assertEquals(BookingStatus.PENDING, transfer.getStatus());
        assertNull(transfer.getExternalId());
        assertEquals(epoch + 1, transfer.getIdempotencyEpoch());
    }

    @Test
    void shouldCreateOrder() {
        UUID flightResourceId = UUID.randomUUID();
        UUID hotelResourceId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(
                                BookingType.FLIGHT, flightResourceId),
                        validHotelStep(hotelResourceId, BigDecimal.ZERO)));

        when(repository.save(any(CompositeOrder.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.createOrder(request);

        assertEquals(OrderStatus.NEW, response.status());
        assertEquals(2, response.bookingSteps().size());

        assertEquals(
                BookingType.FLIGHT,
                response.bookingSteps().get(0).type());
        assertEquals(
                flightResourceId,
                response.bookingSteps().get(0).resourceId());

        assertEquals(
                BookingType.HOTEL,
                response.bookingSteps().get(1).type());
        assertEquals(
                hotelResourceId,
                response.bookingSteps().get(1).resourceId());

        verify(repository).save(any(CompositeOrder.class));
        verify(outboxService).saveOrderCreatedEvent(any(CompositeOrder.class));
    }

    @Test
    void shouldCreateOrderWithPricesAndCalculateServiceFee() {
        UUID flightResourceId = UUID.randomUUID();
        UUID hotelResourceId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(
                                BookingType.FLIGHT, flightResourceId, new BigDecimal("20000.00")),
                        validHotelStep(hotelResourceId, new BigDecimal("10000.00"))));

        when(repository.save(any(CompositeOrder.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.createOrder(request);

        assertEquals(OrderStatus.NEW, response.status());
        assertEquals(2, response.bookingSteps().size());
        assertEquals(new BigDecimal("20000.00"), response.bookingSteps().get(0).price());
        assertEquals(new BigDecimal("10000.00"), response.bookingSteps().get(1).price());

        // 30000 * 0.0067 = 201.00
        assertEquals(new BigDecimal("30000.00"), response.basePrice());
        assertEquals(new BigDecimal("201.00"), response.serviceFee());
        assertEquals(new BigDecimal("30201.00"), response.totalPrice());

        verify(repository).save(any(CompositeOrder.class));
        verify(outboxService).saveOrderCreatedEvent(any(CompositeOrder.class));
    }

    @Test
    void shouldCreateOrderWithRoundTripAndAllOptionsAndPassengersAndContact() {
        UUID flightOutId = UUID.randomUUID();
        UUID flightReturnId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID insuranceId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();

        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, flightOutId),
                new CreateBookingStepRequest(BookingType.FLIGHT, flightReturnId, FlightDirection.RETURN),
                validHotelStep(hotelId, BigDecimal.ZERO),
                new CreateBookingStepRequest(BookingType.INSURANCE, insuranceId),
                new CreateBookingStepRequest(BookingType.TRANSFER, transferId)
        );

        List<PassengerRequest> passengers = List.of(
                new PassengerRequest(
                        PassengerType.ADULT,
                        "Иван",
                        "Иванов",
                        LocalDate.of(1990, 5, 15),
                        "Россия",
                        "Паспорт РФ",
                        "4510 123456"
                ),
                new PassengerRequest(
                        PassengerType.CHILD,
                        "Анна",
                        "Иванова",
                        LocalDate.of(2015, 8, 20),
                        "Россия",
                        "Свидетельство о рождении",
                        "II-АБ 654321"
                ),
                new PassengerRequest(
                        PassengerType.INFANT,
                        "Михаил",
                        "Иванов",
                        LocalDate.of(2024, 1, 10),
                        "Россия",
                        "Свидетельство о рождении",
                        "III-ВГ 789012"
                )
        );

        CustomerContactRequest contact = new CustomerContactRequest(
                "+79991234567",
                "ivanov@example.com"
        );

        CreateOrderRequest request = new CreateOrderRequest(bookings, passengers, contact);

        when(repository.save(any(CompositeOrder.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.createOrder(request);

        assertEquals(OrderStatus.NEW, response.status());
        assertEquals(5, response.bookingSteps().size());
        assertEquals(3, response.passengers().size());
        assertNotNull(response.customerContact());
        assertEquals("+79991234567", response.customerContact().phone());
        assertEquals("ivanov@example.com", response.customerContact().email());

        // Check passengers mapping
        assertEquals("Иван", response.passengers().get(0).firstName());
        assertEquals(PassengerType.ADULT, response.passengers().get(0).type());
        assertEquals("Анна", response.passengers().get(1).firstName());
        assertEquals(PassengerType.CHILD, response.passengers().get(1).type());
        assertEquals("Михаил", response.passengers().get(2).firstName());
        assertEquals(PassengerType.INFANT, response.passengers().get(2).type());

        // Check bookings mapping
        assertEquals(BookingType.FLIGHT, response.bookingSteps().get(0).type());
        assertEquals(flightOutId, response.bookingSteps().get(0).resourceId());
        assertEquals(BookingType.FLIGHT, response.bookingSteps().get(1).type());
        assertEquals(flightReturnId, response.bookingSteps().get(1).resourceId());
        assertEquals(FlightDirection.OUTBOUND, response.bookingSteps().get(0).flightDirection());
        assertEquals(FlightDirection.RETURN, response.bookingSteps().get(1).flightDirection());
        assertEquals(BookingType.HOTEL, response.bookingSteps().get(2).type());
        assertEquals(BookingType.INSURANCE, response.bookingSteps().get(3).type());
        assertEquals(BookingType.TRANSFER, response.bookingSteps().get(4).type());

        verify(repository).save(any(CompositeOrder.class));
        verify(outboxService).saveOrderCreatedEvent(any(CompositeOrder.class));
    }

    @Test
    void shouldRejectDuplicateBookingTypes() {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(
                                BookingType.FLIGHT, UUID.randomUUID()),
                        new CreateBookingStepRequest(
                                BookingType.HOTEL, UUID.randomUUID()),
                        new CreateBookingStepRequest(
                                BookingType.HOTEL, UUID.randomUUID())));

        assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request));

        verify(repository, never()).save(any());
    }

    @Test
    void shouldRejectOrderWithoutFlight() {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new CreateBookingStepRequest(BookingType.HOTEL, UUID.randomUUID()))
        );

        assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request));

        verify(repository, never()).save(any());
    }

    @Test
    void shouldRejectMoreThanTwoFlights() {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                        new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                        new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID())));

        assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request));

        verify(repository, never()).save(any());
    }

    @Test
    void shouldRejectDuplicateResourceIds() {
        UUID resourceId = UUID.randomUUID();
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(BookingType.FLIGHT, resourceId),
                        new CreateBookingStepRequest(BookingType.FLIGHT, resourceId)));

        assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request));

        verify(repository, never()).save(any());
    }

    @Test
    void shouldThrowWhenOrderNotFound() {
        UUID id = UUID.randomUUID();

        when(repository.findById(id))
                .thenReturn(Optional.empty());

        assertThrows(
                OrderNotFoundException.class,
                () -> service.getOrder(id));

        verify(repository).findById(id);
    }

    @Test
    void shouldStartOrder() {
        UUID id = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        order.startProcessing();
        order.complete();

        when(orchestrationService.orchestrate(id))
                .thenReturn(order);

        OrderResponse response = service.startOrder(id);

        assertEquals(OrderStatus.COMPLETED, response.status());
        verify(orchestrationService).orchestrate(id);
    }

    @Test
    void shouldThrowWhenStartingMissingOrder() {
        UUID id = UUID.randomUUID();

        when(orchestrationService.orchestrate(id))
                .thenThrow(new OrderNotFoundException(id));

        assertThrows(
                OrderNotFoundException.class,
                () -> service.startOrder(id));
    }

    @Test
    void shouldCancelOrder() {
        UUID id = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        order.startProcessing();
        order.startCancelling();
        order.cancel();

        when(orchestrationService.cancel(id))
                .thenReturn(order);

        OrderResponse response = service.cancelOrder(id);

        assertEquals(OrderStatus.CANCELLED, response.status());
        verify(orchestrationService).cancel(id);
    }

    @Test
    void shouldThrowWhenCancellingMissingOrder() {
        UUID id = UUID.randomUUID();

        when(orchestrationService.cancel(id))
                .thenThrow(new OrderNotFoundException(id));

        assertThrows(
                OrderNotFoundException.class,
                () -> service.cancelOrder(id));
        verify(orchestrationService).cancel(id);
    }

    @Test
    void shouldCreateOrderWithMultipleHotelRoomsAndCalculatePricing() {
        UUID hotelId = UUID.randomUUID();

        UUID catalogRoomId = UUID.randomUUID();
        List<HotelRoomRequest> rooms = List.of(
                new HotelRoomRequest(
                        catalogRoomId,
                        catalogRoomId.toString(),
                        "Люкс",
                        "С завтраком",
                        "BB",
                        new BigDecimal("12000.00"),
                        2,
                        "Бесплатная отмена до 14:00 дня заезда",
                        "Завтрак включен"
                ),
                new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Без питания", null, new BigDecimal("8000.00"), 1, null, "Невозвратный тариф")
        );

        CreateBookingStepRequest hotelStepReq = new CreateBookingStepRequest(
                BookingType.HOTEL,
                hotelId,
                null,
                3,
                "2026-12-10",
                "2026-12-15",
                rooms
        );

        CreateBookingStepRequest flightStep = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                BigDecimal.ZERO
        );

        CreateOrderRequest request = new CreateOrderRequest(List.of(flightStep, hotelStepReq));

        when(repository.save(any(CompositeOrder.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.createOrder(request);

        assertEquals(OrderStatus.NEW, response.status());
        assertEquals(2, response.bookingSteps().size());

        var stepResponse = response.bookingSteps().get(1);
        assertEquals(BookingType.HOTEL, stepResponse.type());
        assertEquals(hotelId, stepResponse.resourceId());
        assertEquals("2026-12-10", stepResponse.checkIn());
        assertEquals("2026-12-15", stepResponse.checkOut());
        assertEquals(new BigDecimal("32000.00"), stepResponse.price());
        assertEquals(3, stepResponse.roomsCount());
        assertNotNull(stepResponse.rooms());
        assertEquals(2, stepResponse.rooms().size());

        var room1 = stepResponse.rooms().get(0);
        assertEquals(catalogRoomId, room1.roomId());
        assertEquals(catalogRoomId.toString(), room1.variantId());
        assertEquals("Люкс", room1.category());
        assertEquals("С завтраком", room1.tariff());
        assertEquals("BB", room1.mealType());
        assertEquals(new BigDecimal("12000.00"), room1.price());
        assertEquals(2, room1.quantity());
        assertEquals("Бесплатная отмена до 14:00 дня заезда", room1.cancellationPolicy());
        assertEquals("Завтрак включен", room1.stayConditions());

        var room2 = stepResponse.rooms().get(1);
        assertEquals("Стандарт", room2.category());
        assertEquals("Без питания", room2.tariff());
        assertEquals(new BigDecimal("8000.00"), room2.price());
        assertEquals(1, room2.quantity());
        assertEquals("Невозвратный тариф", room2.stayConditions());

        // Base price: 32000.00, fee (0.67%): 214.40, total: 32214.40
        assertEquals(new BigDecimal("32000.00"), response.basePrice());
        assertEquals(new BigDecimal("214.40"), response.serviceFee());
        assertEquals(new BigDecimal("32214.40"), response.totalPrice());

        verify(repository).save(any(CompositeOrder.class));
        verify(outboxService).saveOrderCreatedEvent(any(CompositeOrder.class));
    }

    @Test
    void shouldRejectWhenRoomsCountDoesNotMatchRoomsSize() {
        CreateBookingStepRequest flightStep = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID()
        );
        CreateBookingStepRequest hotelStepReq = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                3,
                "2026-12-10",
                "2026-12-15",
                List.of(
                        new HotelRoomRequest(UUID.randomUUID(), null, "Люкс", "С завтраком", null, new BigDecimal("5000.00"), 1, null, null),
                        new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("5000.00"), 1, null, null)
                )
        );

        CreateOrderRequest request = new CreateOrderRequest(List.of(flightStep, hotelStepReq));

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request)
        );
        assertTrue(ex.getMessage().contains("Rooms count"));
    }

    @Test
    void shouldRejectWhenRoomsCountSpecifiedWithoutRooms() {
        CreateBookingStepRequest flightStep = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID()
        );
        CreateBookingStepRequest hotelStepReq = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                2,
                "2026-12-10",
                "2026-12-15",
                null
        );

        CreateOrderRequest request = new CreateOrderRequest(List.of(flightStep, hotelStepReq));

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request)
        );
        assertTrue(ex.getMessage().contains("Rooms must not be empty"));
    }

    @Test
    void shouldRejectRoomsForNonHotelBookingStep() {
        CreateBookingStepRequest flightStep = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                1,
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Люкс", "Тариф", null, new BigDecimal("10000.00"), 1, null, null))
        );

        CreateOrderRequest request = new CreateOrderRequest(List.of(flightStep));

        assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request)
        );
    }

    @Test
    void shouldRejectWhenStepPriceDoesNotMatchTotalRoomsPrice() {
        CreateBookingStepRequest flightStep = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID()
        );
        CreateBookingStepRequest hotelStepReq = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("15000.00"),
                2,
                "2026-12-10",
                "2026-12-15",
                List.of(
                        new HotelRoomRequest(UUID.randomUUID(), null, "Люкс", "С завтраком", null, new BigDecimal("6000.00"), 1, null, null),
                        new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("6000.00"), 1, null, null)
                )
        );

        CreateOrderRequest request = new CreateOrderRequest(List.of(flightStep, hotelStepReq));

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(request)
        );
        assertTrue(ex.getMessage().contains("does not match total room price"));
    }

    @Test
    void shouldStartOrderAsyncSuccessfully() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.startOrderAsync(orderId);

        assertNotNull(response);
        assertEquals(OrderStatus.PROCESSING, response.status());
        verify(repository).save(order);
    }

    @Test
    void shouldRejectStartOrderAsyncWhenOrderNotInNewStatus() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        order.startProcessing();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));

        assertThrows(
                com.tamada.travel.orchestrator.exception.InvalidStateTransitionException.class,
                () -> service.startOrderAsync(orderId)
        );
        verify(repository, never()).save(order);
    }

    @Test
    void shouldStartOrderAsyncFromFailedStatusSuccessfully() {
        UUID orderId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        order.startProcessing();
        order.fail("Previous failure", "Hotel failed");

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.startOrderAsync(orderId);

        assertNotNull(response);
        assertEquals(OrderStatus.PROCESSING, response.status());
        verify(repository).save(order);
    }

    @Test
    void shouldReplaceHotelSuccessfullyWhenHotelFailed() {
        UUID orderId = UUID.randomUUID();
        UUID oldHotelId = UUID.randomUUID();
        UUID newHotelId = UUID.randomUUID();

        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        BookingStep flightStep = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("15000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(flightStep, "id", UUID.randomUUID());
        BookingStep hotelStep = order.addBookingStep(BookingType.HOTEL, oldHotelId, new BigDecimal("8000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(hotelStep, "id", UUID.randomUUID());

        order.startProcessing();
        flightStep.startProcessing();
        flightStep.confirm("flight-ext-123");
        hotelStep.startProcessing();
        hotelStep.fail("409", "Not available", "Room not available", null);
        order.fail("Room not available", "Room not available");

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        ReplaceHotelRequest request = new ReplaceHotelRequest(
                newHotelId,
                new BigDecimal("9500.00"),
                "2026-12-12",
                "2026-12-18",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("9500.00"), 1, null, null))
        );
        OrderResponse response = service.replaceHotel(orderId, request);

        assertNotNull(response);
        BookingStepResponse updatedHotel = response.bookingSteps().stream()
                .filter(s -> s.type() == BookingType.HOTEL)
                .findFirst()
                .orElseThrow();

        assertEquals(newHotelId, updatedHotel.resourceId());
        assertEquals(BookingStatus.PENDING, updatedHotel.status());
        assertEquals(new BigDecimal("9500.00"), updatedHotel.price());
        assertEquals("2026-12-12", updatedHotel.checkIn());
        assertEquals("2026-12-18", updatedHotel.checkOut());
        // Verify no compensator call because old hotel was FAILED, not CONFIRMED
        verify(compensator, never()).compensateSingleStep(any(), any(), any(), any());
        verify(repository).save(order);
    }

    @Test
    void shouldReplaceHotelWithPartialCompensationWhenHotelConfirmed() {
        UUID orderId = UUID.randomUUID();
        UUID oldHotelId = UUID.randomUUID();
        UUID newHotelId = UUID.randomUUID();
        UUID hotelStepId = UUID.randomUUID();

        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        BookingStep flightStep = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("15000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(flightStep, "id", UUID.randomUUID());
        BookingStep hotelStep = order.addBookingStep(BookingType.HOTEL, oldHotelId, new BigDecimal("8000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(hotelStep, "id", hotelStepId);

        order.startProcessing();
        flightStep.startProcessing();
        flightStep.confirm(UUID.randomUUID().toString());
        hotelStep.startProcessing();
        hotelStep.confirm(UUID.randomUUID().toString());
        order.complete();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));
        doAnswer(invocation -> {
            hotelStep.startCancelling();
            hotelStep.cancel();
            return null;
        }).when(compensator).compensateSingleStep(eq(orderId), eq(hotelStepId), any(), any());

        ReplaceHotelRequest request = new ReplaceHotelRequest(
                newHotelId,
                new BigDecimal("11000.00"),
                "2026-12-15",
                "2026-12-20",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Люкс", "С завтраком", null, new BigDecimal("11000.00"), 1, null, null))
        );
        OrderResponse response = service.replaceHotel(orderId, request);

        assertNotNull(response);
        // Verify partial compensation called for hotel
        verify(compensator).compensateSingleStep(eq(orderId), eq(hotelStepId), any(), any());

        BookingStepResponse updatedHotel = response.bookingSteps().stream()
                .filter(s -> s.type() == BookingType.HOTEL)
                .findFirst()
                .orElseThrow();

        assertEquals(newHotelId, updatedHotel.resourceId());
        assertEquals(BookingStatus.PENDING, updatedHotel.status());
        assertEquals("2026-12-15", updatedHotel.checkIn());
        assertEquals("2026-12-20", updatedHotel.checkOut());
        // Flight ticket is preserved
        BookingStepResponse flight = response.bookingSteps().stream()
                .filter(s -> s.type() == BookingType.FLIGHT)
                .findFirst()
                .orElseThrow();
        assertEquals(BookingStatus.CONFIRMED, flight.status());
    }

    @Test
    void shouldReplaceStepSuccessfully() {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        UUID newResourceId = UUID.randomUUID();

        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        BookingStep transferStep = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), new BigDecimal("2000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(transferStep, "id", stepId);

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CreateBookingStepRequest request = new CreateBookingStepRequest(BookingType.TRANSFER, newResourceId, new BigDecimal("2500.00"));
        OrderResponse response = service.replaceStep(orderId, stepId, request);

        assertNotNull(response);
        BookingStepResponse updated = response.bookingSteps().stream()
                .filter(s -> s.type() == BookingType.TRANSFER).findFirst().orElseThrow();
        assertEquals(newResourceId, updated.resourceId());
        assertEquals(BookingStatus.PENDING, updated.status());
        assertEquals(new BigDecimal("2500.00"), updated.price());
    }

    @Test
    void shouldUseFullCancellationForLastConfirmedStep() {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();

        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        BookingStep step = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("8000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(step, "id", stepId);
        order.startProcessing();
        step.startProcessing();
        step.confirm(UUID.randomUUID().toString());
        order.complete();

        when(repository.findById(orderId)).thenReturn(Optional.of(order));

        when(compensator.cancelConfirmedSteps(orderId, true)).thenReturn(order);
        OrderResponse response = service.cancelStep(orderId, stepId);

        assertNotNull(response);
        verify(compensator).cancelConfirmedSteps(orderId, true);
        verify(repository, never()).save(any());
    }

    @Test
    void shouldRejectOrderCreationWithInvalidPassengerGroup() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00"))
        );
        List<PassengerRequest> passengers = List.of(
                new PassengerRequest(
                        PassengerType.INFANT,
                        "Михаил",
                        "Иванов",
                        LocalDate.of(2025, 1, 10),
                        "Россия",
                        "Свидетельство о рождении",
                        "III-ВГ 789012"
                )
        );
        CreateOrderRequest request = new CreateOrderRequest(bookings, passengers, null);

        assertThrows(InvalidBookingDataException.class, () -> service.createOrder(request));
        verify(repository, never()).save(any());
    }

    @Test
    void shouldCreateOrderWithRoomIdOnlyWithoutCategoryAndTariff() {
        UUID hotelId = UUID.randomUUID();
        UUID catalogRoomId = UUID.randomUUID();

        CreateBookingStepRequest flightStep = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                new BigDecimal("10000.00")
        );
        CreateBookingStepRequest hotelStep = new CreateBookingStepRequest(
                BookingType.HOTEL,
                hotelId,
                null,
                2,
                "2026-12-10",
                "2026-12-15",
                List.of(new HotelRoomRequest(
                        catalogRoomId,
                        null,
                        null,
                        null,
                        "BB",
                        new BigDecimal("8500.00"),
                        2,
                        null,
                        null
                ))
        );

        when(repository.save(any(CompositeOrder.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse response = service.createOrder(new CreateOrderRequest(List.of(flightStep, hotelStep)));

        var mappedHotel = response.bookingSteps().get(1);
        assertEquals(2, mappedHotel.roomsCount());
        assertEquals(new BigDecimal("17000.00"), mappedHotel.price());
        assertEquals(catalogRoomId, mappedHotel.rooms().get(0).roomId());
        assertEquals("BB", mappedHotel.rooms().get(0).tariff());
        assertEquals(2, mappedHotel.rooms().get(0).quantity());
    }

    @Test
    void shouldValidateAndCalculateInsuranceAndSingleServiceFeeOnCreateAndRecalculateOnStepCancel() {
        UUID flightId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID insuranceId = UUID.randomUUID();

        CreateBookingStepRequest flight = new CreateBookingStepRequest(
                BookingType.FLIGHT, flightId, new BigDecimal("10000.00")
        );
        CreateBookingStepRequest hotel = new CreateBookingStepRequest(
                BookingType.HOTEL,
                hotelId,
                new BigDecimal("9100.00"),
                1,
                "2026-12-10",
                "2026-12-16",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("9100.00"), 1, null, null))
        );
        CreateBookingStepRequest insurance = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                insuranceId,
                new BigDecimal("892.50"),
                null, null, null, null,
                null, null, "BASIC", 7
        );
        List<PassengerRequest> passengers = List.of(
                new PassengerRequest(PassengerType.ADULT, "Иван", "Иванов", LocalDate.of(1990, 1, 1), "RU", "PASSPORT", "1"),
                new PassengerRequest(PassengerType.CHILD, "Мария", "Иванова", LocalDate.of(1992, 2, 2), "RU", "PASSPORT", "2")
        );

        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        OrderResponse created = service.createOrder(new CreateOrderRequest(List.of(flight, hotel, insurance), passengers, null));

        // 10000 + 9100 + 892.50 = 19992.50 -> 0.67% = 133.95 -> 20126.45
        assertEquals(new BigDecimal("19992.50"), created.basePrice());
        assertEquals(new BigDecimal("133.95"), created.serviceFee());
        assertEquals(new BigDecimal("20126.45"), created.totalPrice());
        assertEquals(7, created.bookingSteps().get(2).durationDays());

        // Now test cancelling pending insurance step -> base 19100.00, fee 127.97, total 19227.97
        UUID orderId = UUID.randomUUID();
        CompositeOrder storedOrder = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep f = storedOrder.addBookingStep(BookingType.FLIGHT, flightId, new BigDecimal("10000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(f, "id", UUID.randomUUID());
        BookingStep h = storedOrder.addBookingStep(BookingType.HOTEL, hotelId, new BigDecimal("9100.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(h, "id", UUID.randomUUID());
        BookingStep ins = storedOrder.addBookingStep(BookingType.INSURANCE, insuranceId, new BigDecimal("892.50"));
        UUID insStepId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(ins, "id", insStepId);

        when(repository.findById(orderId)).thenReturn(Optional.of(storedOrder));

        OrderResponse afterCancel = service.cancelStep(orderId, insStepId);
        assertEquals(BookingStatus.CANCELLED, afterCancel.bookingSteps().get(2).status());
        assertEquals(new BigDecimal("19100.00"), afterCancel.basePrice());
        assertEquals(new BigDecimal("127.97"), afterCancel.serviceFee());
        assertEquals(new BigDecimal("19227.97"), afterCancel.totalPrice());
    }

    @Test
    void shouldKeepChildDiscountAndFreeInfantWhenHotelCancellationShortensInsurance() {
        var order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        var flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(flight, "id", UUID.randomUUID());
        flight.setFlightDates("2026-12-10", "2026-12-10");
        var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("9100.00"));
        UUID hotelStepId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", hotelStepId);
        hotel.setStayDates("2026-12-10", "2026-12-16");
        var insurance = order.addBookingStep(BookingType.INSURANCE, UUID.randomUUID(), new BigDecimal("892.50"));
        org.springframework.test.util.ReflectionTestUtils.setField(insurance, "id", UUID.randomUUID());
        org.springframework.test.util.ReflectionTestUtils.setField(insurance, "insurancePlan", com.tamada.travel.orchestrator.model.InsurancePlan.BASIC);
        insurance.updateInsurancePricing(7, new BigDecimal("892.50"));
        for (var type : List.of(PassengerType.ADULT, PassengerType.CHILD, PassengerType.INFANT)) {
            order.addPassenger(type, "First", "Last", LocalDate.of(2020, 1, 1), "RU", "PASSPORT", "1");
        }
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        var response = service.cancelStep(orderId, hotelStepId);

        assertEquals(1, insurance.getDurationDays());
        assertEquals(new BigDecimal("127.50"), insurance.getPrice());
        assertEquals(new BigDecimal("10127.50"), response.basePrice());
        assertEquals(new BigDecimal("67.85"), response.serviceFee());
        assertEquals(new BigDecimal("10195.35"), response.totalPrice());
    }

    @Test
    void shouldCalculateReplacementInsuranceForMixedGroupWithoutMultiplyingTotalAgain() {
        var order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        var flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00"));
        flight.setFlightDates("2026-12-10", "2026-12-16");
        var insurance = order.addBookingStep(BookingType.INSURANCE, UUID.randomUUID(), new BigDecimal("892.50"));
        UUID stepId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(insurance, "id", stepId);
        for (var type : List.of(PassengerType.ADULT, PassengerType.CHILD, PassengerType.INFANT)) {
            order.addPassenger(type, "First", "Last", LocalDate.of(2020, 1, 1), "RU", "PASSPORT", "1");
        }
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));
        var request = new CreateBookingStepRequest(BookingType.INSURANCE, UUID.randomUUID(),
                new BigDecimal("1071.00"), null, null, null, null, null, null, "EXTENDED", 7);

        var response = service.modifyStep(orderId, stepId, BookingType.INSURANCE, request);

        assertEquals(new BigDecimal("1071.00"), insurance.getPrice());
        assertEquals(7, insurance.getDurationDays());
        assertEquals(new BigDecimal("11071.00"), response.basePrice());
        assertEquals(new BigDecimal("74.18"), response.serviceFee());
        assertEquals(new BigDecimal("11145.18"), response.totalPrice());
        verifyNoInteractions(compensator);
    }

    @Test
    void shouldRejectInvalidInsuranceReplacementBeforeCancellingConfirmedBooking() {
        var order = CompositeOrder.create();
        UUID orderId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        var flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), BigDecimal.TEN);
        flight.setFlightDates("2026-12-10", "2026-12-16");
        var insurance = order.addBookingStep(BookingType.INSURANCE, UUID.randomUUID(), new BigDecimal("892.50"));
        UUID stepId = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(insurance, "id", stepId);
        insurance.startProcessing();
        insurance.confirm(UUID.randomUUID().toString());
        order.addPassenger(PassengerType.ADULT, "First", "Last", LocalDate.of(1990, 1, 1), "RU", "PASSPORT", "1");
        order.addPassenger(PassengerType.CHILD, "Child", "Last", LocalDate.of(2020, 1, 1), "RU", "PASSPORT", "2");
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        var request = new CreateBookingStepRequest(BookingType.INSURANCE, UUID.randomUUID(),
                new BigDecimal("1050.00"), null, null, null, null, null, null, "BASIC", 7);

        assertThrows(InvalidBookingDataException.class, () -> service.modifyStep(orderId, stepId, BookingType.INSURANCE, request));
        verifyNoInteractions(compensator);
        assertEquals(BookingStatus.CONFIRMED, insurance.getStatus());
        assertEquals(new BigDecimal("892.50"), insurance.getPrice());
    }

    @Test
    void shouldRejectTamperedInsurancePriceOnCreateOrder() {
        CreateBookingStepRequest flight = new CreateBookingStepRequest(
                BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")
        );
        CreateBookingStepRequest hotel = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("8000.00"),
                1,
                "2026-12-10",
                "2026-12-16",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("8000.00"), 1, null, null))
        );
        CreateBookingStepRequest tamperedInsurance = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                new BigDecimal("10.00"),
                null, null, null, null,
                null, null, "EXTENDED", 7
        );
        List<PassengerRequest> passengers = List.of(
                new PassengerRequest(PassengerType.ADULT, "Иван", "Иванов", LocalDate.of(1990, 1, 1), "RU", "PASSPORT", "1"),
                new PassengerRequest(PassengerType.ADULT, "Мария", "Иванова", LocalDate.of(1992, 2, 2), "RU", "PASSPORT", "2")
        );

        assertThrows(
                InvalidBookingDataException.class,
                () -> service.createOrder(new CreateOrderRequest(List.of(flight, hotel, tamperedInsurance), passengers, null))
        );
        verify(repository, never()).save(any());
    }

    @Test
    void shouldCancelPendingAndFailedStepsExplicitlyToCancelledStatusAndRecordHistory() {
        UUID orderId = UUID.randomUUID();
        UUID failedHotelStepId = UUID.randomUUID();
        UUID pendingTransferStepId = UUID.randomUUID();

        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        BookingStep flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(flight, "id", UUID.randomUUID());
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("8000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", failedHotelStepId);
        BookingStep transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), new BigDecimal("2000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "id", pendingTransferStepId);

        order.startProcessing();
        flight.startProcessing();
        flight.confirm("flight-ext-1");
        hotel.startProcessing();
        hotel.fail("RESOURCE_UNAVAILABLE", "No rooms", "Отель недоступен", null);
        order.fail("No rooms", "Отель недоступен");

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // 1. Cancel FAILED hotel step -> must explicitly become CANCELLED
        OrderResponse afterHotelCancel = service.cancelStep(orderId, failedHotelStepId);
        assertEquals(BookingStatus.CANCELLED, afterHotelCancel.bookingSteps().get(1).status());
        assertEquals("Отменено пользователем", afterHotelCancel.bookingSteps().get(1).cancellationReason());
        assertEquals("Услуга отменена пользователем.", afterHotelCancel.bookingSteps().get(1).userMessage());
        assertEquals(new BigDecimal("10000.00"), afterHotelCancel.basePrice());
        assertEquals(BookingStatus.CANCELLED, transfer.getStatus());

        long manualCancelOps = order.getOperationHistory().stream()
                .filter(h -> "MANUAL_CANCEL".equals(h.getOperationType()) && "CANCELLED".equals(h.getStatus()))
                .count();
        assertEquals(2, manualCancelOps);
        verify(compensator, never()).compensateSingleStep(any(), any(), any(), any());
        verify(sagaLock, times(1)).executeWithLock(eq(orderId), any(java.util.function.Supplier.class));
    }

    @Test
    void shouldAcquireSagaLockForStartAsyncReplaceHotelAndCancelStep() {
        UUID orderId = UUID.randomUUID();
        UUID hotelStepId = UUID.randomUUID();
        CompositeOrder order = CompositeOrder.create();
        org.springframework.test.util.ReflectionTestUtils.setField(order, "id", orderId);
        BookingStep flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(flight, "id", UUID.randomUUID());
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("5000.00"));
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", hotelStepId);

        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any(CompositeOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.replaceHotel(orderId, new ReplaceHotelRequest(
                UUID.randomUUID(),
                new BigDecimal("6000.00"),
                "2026-12-10",
                "2026-12-15",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("6000.00"), 1, null, null))
        ));
        service.cancelStep(orderId, hotelStepId);
        service.startOrderAsync(orderId);

        verify(sagaLock, times(3)).executeWithLock(eq(orderId), any(java.util.function.Supplier.class));
    }

    @Test
    void shouldRejectReplacementTypeMismatchBeforeCompensation() {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        var order = CompositeOrder.create();
        var step = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        org.springframework.test.util.ReflectionTestUtils.setField(step, "id", stepId);
        step.startProcessing();
        step.confirm("confirmed-flight");
        when(repository.findById(orderId)).thenReturn(Optional.of(order));

        assertThrows(InvalidBookingDataException.class, () -> service.replaceStep(orderId, stepId,
                new CreateBookingStepRequest(BookingType.INSURANCE, UUID.randomUUID())));

        assertEquals(BookingStatus.CONFIRMED, step.getStatus());
        verifyNoInteractions(compensator);
        verify(repository, never()).save(any());
    }

    @Test
    void shouldRejectDuplicateResourceBeforeCompensation() {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        var order = CompositeOrder.create();
        var flight = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", stepId);
        hotel.startProcessing();
        hotel.confirm("confirmed-hotel");
        when(repository.findById(orderId)).thenReturn(Optional.of(order));

        assertThrows(InvalidBookingDataException.class, () -> service.replaceStep(orderId, stepId,
                validHotelStep(flight.getResourceId(), BigDecimal.ZERO)));

        verifyNoInteractions(compensator);
        verify(repository, never()).save(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = BookingStatus.class,
            names = {"PENDING", "FAILED", "CANCELLED", "PROCESSING", "CANCELLING"})
    void shouldValidateDependentTransferBeforeHotelReplacement(BookingStatus transferStatus) {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        var order = CompositeOrder.create();
        var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        org.springframework.test.util.ReflectionTestUtils.setField(hotel, "id", stepId);
        var transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID());
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "status", transferStatus);
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        var request = validHotelStep(UUID.randomUUID(), BigDecimal.ZERO);
        if (transferStatus == BookingStatus.PENDING || transferStatus == BookingStatus.FAILED
                || transferStatus == BookingStatus.CANCELLED) {
            when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
            assertDoesNotThrow(() -> service.replaceStep(orderId, stepId, request));
            assertEquals(request.resourceId(), hotel.getResourceId());
        } else {
            assertThrows(InvalidBookingDataException.class, () -> service.replaceStep(orderId, stepId, request));
            verify(repository, never()).save(any());
        }
        verifyNoInteractions(compensator);
    }

    @Test
    void shouldPreserveReturnDirectionOnReplacement() {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        var order = CompositeOrder.create();
        var step = order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        step.setFlightDirection(FlightDirection.RETURN);
        org.springframework.test.util.ReflectionTestUtils.setField(step, "id", stepId);
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        assertThrows(InvalidBookingDataException.class, () -> service.replaceStep(orderId, stepId,
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID())));
        verifyNoInteractions(compensator);
        var request = new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID(), FlightDirection.RETURN);
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var response = service.replaceStep(orderId, stepId, request);
        assertEquals(FlightDirection.RETURN, response.bookingSteps().getFirst().flightDirection());
    }

    private CreateBookingStepRequest validHotelStep(UUID hotelId, BigDecimal price) {
        return new CreateBookingStepRequest(
                BookingType.HOTEL,
                hotelId,
                price,
                1,
                "2026-12-10",
                "2026-12-15",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, price, 1, null, null))
        );
    }

    @Test
    void transferReplacementUsesNewUserTimes() {
        UUID orderId = UUID.randomUUID(), stepId = UUID.randomUUID();
        UUID replacementVehicleId = UUID.randomUUID();
        var order = CompositeOrder.create();
        order.addBookingStep(BookingType.HOTEL, UUID.randomUUID()).retainHotelAddress("Exact street, 42");
        var catalog = mock(com.tamada.travel.orchestrator.client.SupplierCatalogClient.class);
        when(catalog.transferRouteType(replacementVehicleId)).thenReturn("ROUND_TRIP");
        service.setTransferDetailsService(new TransferDetailsService(catalog));
        var transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID());
        org.springframework.test.util.ReflectionTestUtils.setField(transfer, "id", stepId);
        transfer.setTransferDetails("Old street", "2026-12-12T20:00:00Z", null, "ONE_WAY");
        when(repository.findById(orderId)).thenReturn(Optional.of(order));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        service.replaceStep(orderId, stepId, new CreateBookingStepRequest(
                BookingType.TRANSFER, replacementVehicleId, BigDecimal.TEN, null,
                null, null, null, null, null, null, null, null,
                "Untrusted street", "2026-12-12T23:50:00+03:00", "2026-12-15T10:00:00+03:00", "ONE_WAY"));
        assertEquals("2026-12-12T23:50:00+03:00", transfer.getOutboundTime());
        assertEquals("2026-12-15T10:00:00+03:00", transfer.getReturnTime());
        assertEquals("ROUND_TRIP", transfer.getTransferRouteType());
        assertEquals("Exact street, 42", transfer.getDestinationAddress());
    }
}
