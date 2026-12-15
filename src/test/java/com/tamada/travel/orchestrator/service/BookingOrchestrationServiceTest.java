package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.client.BookingClient;
import com.tamada.travel.orchestrator.client.BookingClientRegistry;
import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.client.dto.CancelBookingRequest;
import com.tamada.travel.orchestrator.client.dto.CancelBookingResponse;
import com.tamada.travel.orchestrator.exception.ExternalBookingErrorType;
import com.tamada.travel.orchestrator.exception.ExternalBookingException;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.error.StepErrorMapper;
import com.tamada.travel.orchestrator.service.error.UserErrorMessageResolver;
import com.tamada.travel.orchestrator.service.orchestration.SagaCompensator;
import com.tamada.travel.orchestrator.service.orchestration.SagaExecutionLock;
import com.tamada.travel.orchestrator.service.orchestration.StepExecutor;
import com.tamada.travel.orchestrator.service.orchestration.StepResponseValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BookingOrchestrationServiceTest {

    private final UUID orderId = UUID.randomUUID();
    private final List<BookingType> invocationOrder = new ArrayList<>();
    private final List<BookingType> cancellationOrder = new ArrayList<>();
    private final Map<BookingType, MockBookingClient> clients =
            new EnumMap<>(BookingType.class);

    private CompositeOrder storedOrder;
    private BookingOrchestrationService service;
    private final NoOpTransactionManager transactionManager = new NoOpTransactionManager();

    @BeforeEach
    void setUp() {
        for (BookingType type : BookingType.values()) {
            clients.put(type, new MockBookingClient(
                    type,
                    invocationOrder,
                    cancellationOrder
            ));
        }

        BookingClientRegistry registry = new BookingClientRegistry(
                new ArrayList<>(clients.values())
        );
        TransactionTemplate transactionTemplate = new TransactionTemplate(
                transactionManager
        );

        CompositeOrderRepository repository = createRepository();
        StepResponseValidator validator = new StepResponseValidator();
        UserErrorMessageResolver errorResolver = new UserErrorMessageResolver();
        StepErrorMapper stepErrorMapper = new StepErrorMapper(errorResolver, JsonMapper.builder().build());
        StepExecutor stepExecutor = new StepExecutor(registry, validator, repository, transactionTemplate);
        SagaCompensator compensator = new SagaCompensator(
                registry, validator, repository, transactionTemplate,
                errorResolver, null, stepErrorMapper, null, null, null
        );

        service = new BookingOrchestrationService(
                repository,
                transactionTemplate,
                stepExecutor,
                compensator,
                new SagaExecutionLock(),
                errorResolver,
                null,
                stepErrorMapper,
                null,
                null,
                null,
                null,
                Runnable::run
        );
        service.setPartialCompensationEnabled(false);
    }

    @Test
    void rejectingPriceCancelsOrderWithoutReportingBookingFailure() {
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL);
        order.startProcessing();
        BookingStep flight = order.getBookingSteps().getFirst();
        flight.startProcessing();
        flight.awaitPriceConfirmation(null, new java.math.BigDecimal("7916.17"));
        order.awaitUserConfirmation("PRICE_CHANGED", "Цена изменилась.");

        service.rejectPriceChanges(orderId);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
        assertEquals("Заказ отменён по вашему запросу.", order.getUserMessage());
        assertEquals(order.getUserMessage(), order.getOperationHistory().getLast().getUserMessage());
        assertEquals("Бронирование отеля отменено.", order.getBookingSteps().getLast().getUserMessage());
    }

    @Test
    void shouldLeaveOrderRecoverableWithoutCompensationWhenConfirmationHistoryFails() {
        CompositeOrder order = createOrder(BookingType.HOTEL);
        stubSuccessfulBooking(order.getBookingSteps().getFirst());
        var error = new IllegalStateException("History write failed");
        var resolver = org.mockito.Mockito.mock(UserErrorMessageResolver.class);
        org.mockito.Mockito.when(resolver.formatServiceName(BookingType.HOTEL)).thenThrow(error);
        ReflectionTestUtils.setField(service, "errorMessageResolver", resolver);
        var sse = org.mockito.Mockito.mock(com.tamada.travel.orchestrator.service.sse.OrderSseService.class);
        ReflectionTestUtils.setField(service, "sseService", sse);

        var thrown = assertThrows(IllegalStateException.class, () -> service.orchestrate(orderId));

        assertSame(error, thrown);
        assertEquals(OrderStatus.PROCESSING, order.getStatus());
        assertTrue(cancellationOrder.isEmpty());
        org.mockito.Mockito.verify(sse, org.mockito.Mockito.never()).publishStepStatus(
                org.mockito.ArgumentMatchers.eq(orderId), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(BookingStatus.CONFIRMED),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void shouldPublishConfirmationOnlyAfterHistoryTransactionCommits() {
        CompositeOrder order = createOrder(BookingType.HOTEL);
        BookingStep step = order.getBookingSteps().getFirst();
        stubSuccessfulBooking(step);
        var sse = org.mockito.Mockito.mock(com.tamada.travel.orchestrator.service.sse.OrderSseService.class);
        ReflectionTestUtils.setField(service, "sseService", sse);
        org.mockito.Mockito.doAnswer(invocation -> {
            assertTrue(!transactionManager.active);
            assertTrue(order.getOperationHistory().stream()
                    .anyMatch(operation -> "BOOK".equals(operation.getOperationType())
                            && "CONFIRMED".equals(operation.getStatus())));
            return null;
        }).when(sse).publishStepStatus(org.mockito.ArgumentMatchers.eq(orderId),
                org.mockito.ArgumentMatchers.eq(step.getId()), org.mockito.ArgumentMatchers.eq(BookingType.HOTEL),
                org.mockito.ArgumentMatchers.eq(BookingStatus.CONFIRMED), org.mockito.ArgumentMatchers.anyString());

        service.orchestrate(orderId);

        org.mockito.Mockito.verify(sse).publishStepStatus(orderId, step.getId(), BookingType.HOTEL,
                BookingStatus.CONFIRMED, step.getExternalId());
    }

    @Test
    void shouldPrepareSingletonWithoutRedundantTransactionsInParallelMode() {
        service.setParallelStepsEnabled(true);
        CompositeOrder order = createOrder(BookingType.HOTEL);
        stubSuccessfulBooking(order.getBookingSteps().getFirst());

        service.orchestrate(orderId);

        assertEquals(OrderStatus.COMPLETED, order.getStatus());
        assertEquals(List.of(BookingType.HOTEL), invocationOrder);
        assertEquals(8, transactionManager.transactions);
    }

    @Test
    void shouldPrepareParallelBatchInOneTransactionAfterFlightBarrier() {
        service.setParallelStepsEnabled(true);
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL, BookingType.INSURANCE);
        for (BookingStep step : order.getBookingSteps()) {
            stubSuccessfulBooking(step);
        }
        var flightResponse = clients.get(BookingType.FLIGHT).response;
        clients.get(BookingType.FLIGHT).respondWith(request -> {
            assertEquals(BookingStatus.PENDING, order.getBookingSteps().get(1).getStatus());
            assertEquals(BookingStatus.PENDING, order.getBookingSteps().get(2).getStatus());
            return flightResponse.apply(request);
        });
        var hotelResponse = clients.get(BookingType.HOTEL).response;
        clients.get(BookingType.HOTEL).respondWith(request -> {
            assertEquals(BookingStatus.CONFIRMED, order.getBookingSteps().getFirst().getStatus());
            assertEquals(BookingStatus.PROCESSING, order.getBookingSteps().get(2).getStatus());
            return hotelResponse.apply(request);
        });

        service.orchestrate(orderId);

        assertEquals(OrderStatus.COMPLETED, order.getStatus());
        assertEquals(List.of(BookingType.FLIGHT, BookingType.HOTEL, BookingType.INSURANCE), invocationOrder);
        assertTrue(order.getBookingSteps().stream().allMatch(step -> step.getStatus() == BookingStatus.CONFIRMED));
        assertEquals(13, transactionManager.transactions);
    }

    @Test
    void shouldBookSingleStepSuccessfully() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep step = order.getBookingSteps().getFirst();
        UUID externalBookingId = stubSuccessfulBooking(step);

        service.orchestrate(orderId);

        assertEquals(BookingStatus.CONFIRMED, step.getStatus());
        assertEquals(externalBookingId.toString(), step.getExternalId());
        assertEquals(OrderStatus.COMPLETED, order.getStatus());
    }

    @Test
    void shouldBookMultipleStepsSequentially() {
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL);
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        stubSuccessfulBooking(flightStep);
        stubSuccessfulBooking(hotelStep);

        service.orchestrate(orderId);

        assertEquals(
                List.of(BookingType.FLIGHT, BookingType.HOTEL),
                invocationOrder
        );
        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());
        assertEquals(BookingStatus.CONFIRMED, hotelStep.getStatus());
    }

    @Test
    void shouldUseCorrectClientForBookingType() {
        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL,
                BookingType.INSURANCE,
                BookingType.TRANSFER
        );
        order.getBookingSteps().stream().filter(step -> step.getType() == BookingType.TRANSFER)
                .forEach(step -> step.setTransferDetails("Hotel address", "2026-12-10T10:00:00+03:00", null, "ONE_WAY"));
        order.getBookingSteps().forEach(this::stubSuccessfulBooking);

        service.orchestrate(orderId);

        for (BookingType type : BookingType.values()) {
            assertEquals(1, clients.get(type).requests().size());
        }
    }

    @Test
    void shouldSendResourceIdAndBookingReference() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep step = order.getBookingSteps().getFirst();
        stubSuccessfulBooking(step);

        service.orchestrate(orderId);

        BookingRequest request = clients.get(BookingType.FLIGHT)
                .requests()
                .getFirst();
        assertEquals(step.getResourceId(), request.resourceId());
        assertEquals(step.getId(), request.bookingReference());
    }

    @Test
    void shouldSaveExternalBookingId() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep step = order.getBookingSteps().getFirst();
        UUID externalBookingId = stubSuccessfulBooking(step);

        service.orchestrate(orderId);

        assertEquals(externalBookingId.toString(), step.getExternalId());
    }

    @Test
    void shouldCompleteOrderWhenAllStepsConfirmed() {
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL);
        order.getBookingSteps().forEach(this::stubSuccessfulBooking);

        service.orchestrate(orderId);

        assertEquals(OrderStatus.COMPLETED, order.getStatus());
    }

    @Test
    void shouldFailCurrentStepWhenBookingClientThrows() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep step = order.getBookingSteps().getFirst();
        stubFailedBooking(step);

        service.orchestrate(orderId);

        assertEquals(BookingStatus.FAILED, step.getStatus());
    }

    @Test
    void shouldFailOrderWhenBookingClientThrows() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep step = order.getBookingSteps().getFirst();
        stubFailedBooking(step);

        service.orchestrate(orderId);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @Test
    void shouldFailStepOnBadRequest() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.BAD_REQUEST,
                ExternalBookingErrorType.VALIDATION_ERROR
        );

        assertEquals(
                BookingStatus.FAILED,
                order.getBookingSteps().getFirst().getStatus()
        );
    }

    @Test
    void shouldFailOrderOnBadRequest() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.BAD_REQUEST,
                ExternalBookingErrorType.VALIDATION_ERROR
        );

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @Test
    void shouldFailStepOnNotFound() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.NOT_FOUND,
                ExternalBookingErrorType.NOT_FOUND
        );

        assertEquals(
                BookingStatus.FAILED,
                order.getBookingSteps().getFirst().getStatus()
        );
    }

    @Test
    void shouldFailOrderOnNotFound() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.NOT_FOUND,
                ExternalBookingErrorType.NOT_FOUND
        );

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @Test
    void shouldFailStepOnConflict() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.CONFLICT,
                ExternalBookingErrorType.RESOURCE_UNAVAILABLE
        );

        assertEquals(
                BookingStatus.FAILED,
                order.getBookingSteps().getFirst().getStatus()
        );
    }

    @Test
    void shouldFailOrderOnConflict() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.CONFLICT,
                ExternalBookingErrorType.RESOURCE_UNAVAILABLE
        );

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @Test
    void shouldNotStartNextStepAfterConflict() {
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL);
        BookingStep firstStep = order.getBookingSteps().getFirst();
        stubExternalFailure(
                firstStep,
                HttpStatus.CONFLICT,
                ExternalBookingErrorType.RESOURCE_UNAVAILABLE
        );

        service.orchestrate(orderId);

        assertEquals(1, clients.get(BookingType.FLIGHT).requests().size());
        assertEquals(BookingStatus.FAILED, firstStep.getStatus());
        assertEquals(
                BookingStatus.PENDING,
                order.getBookingSteps().getLast().getStatus()
        );
        assertTrue(clients.get(BookingType.HOTEL).requests().isEmpty());
    }

    @Test
    void shouldFailStepOnExternalServerError() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.INTERNAL_SERVER_ERROR,
                ExternalBookingErrorType.SYSTEM_FAILURE
        );

        assertEquals(
                BookingStatus.FAILED,
                order.getBookingSteps().getFirst().getStatus()
        );
    }

    @Test
    void shouldFailOrderOnExternalServerError() {
        CompositeOrder order = orchestrateExternalFailure(
                HttpStatus.INTERNAL_SERVER_ERROR,
                ExternalBookingErrorType.SYSTEM_FAILURE
        );

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @Test
    void shouldCompensateConfirmedStepsExternally() {
        PartialFailure result = orchestratePartialFailure();

        assertEquals(BookingStatus.CANCELLED, result.flightStep().getStatus());
        assertEquals(BookingStatus.CANCELLED, result.hotelStep().getStatus());
        assertEquals(1, clients.get(BookingType.FLIGHT)
                .cancellationRequests().size());
        assertEquals(1, clients.get(BookingType.HOTEL)
                .cancellationRequests().size());
    }

    @Test
    void shouldCompensateInReverseOrder() {
        orchestratePartialFailure();

        assertEquals(
                List.of(BookingType.HOTEL, BookingType.FLIGHT),
                cancellationOrder
        );
    }

    @Test
    void shouldUseCorrectClientForCancellation() {
        orchestratePartialFailure();

        assertEquals(1, clients.get(BookingType.FLIGHT)
                .cancellationRequests().size());
        assertEquals(1, clients.get(BookingType.HOTEL)
                .cancellationRequests().size());
        assertTrue(clients.get(BookingType.INSURANCE)
                .cancellationRequests().isEmpty());
        assertTrue(clients.get(BookingType.TRANSFER)
                .cancellationRequests().isEmpty());
    }

    @Test
    void shouldSendExternalIdToCancel() {
        PartialFailure result = orchestratePartialFailure();

        assertEquals(
                result.flightExternalId(),
                clients.get(BookingType.FLIGHT)
                        .cancellationRequests().getFirst().bookingId()
        );
        assertEquals(
                result.hotelExternalId(),
                clients.get(BookingType.HOTEL)
                        .cancellationRequests().getFirst().bookingId()
        );
    }

    @Test
    void shouldCancelOrderAfterSuccessfulCompensation() {
        PartialFailure result = orchestratePartialFailure();

        assertEquals(OrderStatus.CANCELLED, result.order().getStatus());
    }

    @Test
    void shouldKeepFailedStepFailed() {
        PartialFailure result = orchestratePartialFailure();

        assertEquals(BookingStatus.FAILED, result.insuranceStep().getStatus());
    }

    @Test
    void shouldKeepPendingStepsPending() {
        PartialFailure result = orchestratePartialFailure();

        assertEquals(BookingStatus.PENDING, result.transferStep().getStatus());
    }

    @Test
    void shouldStartCompensationAfterBookingFailure() {
        orchestratePartialFailure();

        assertEquals(2, cancellationOrder.size());
    }

    @Test
    void shouldNotCallCancelForPendingStep() {
        orchestratePartialFailure();

        assertTrue(clients.get(BookingType.TRANSFER)
                .cancellationRequests().isEmpty());
    }

    @Test
    void shouldNotCallCancelForFailedStep() {
        orchestratePartialFailure();

        assertTrue(clients.get(BookingType.INSURANCE)
                .cancellationRequests().isEmpty());
    }

    @Test
    void shouldFailCompensationWhenExternalIdMissing() {
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL);
        BookingStep flightStep = order.getBookingSteps().getFirst();
        BookingStep hotelStep = order.getBookingSteps().getLast();
        stubSuccessfulBooking(flightStep);
        clients.get(BookingType.HOTEL).respondWith(request -> {
            ReflectionTestUtils.setField(flightStep, "externalId", null);
            throw new RuntimeException("Hotel booking failed");
        });

        InvalidBookingDataException exception = assertThrows(
                InvalidBookingDataException.class,
                () -> service.orchestrate(orderId)
        );

        assertTrue(exception.getMessage().contains("External booking id is missing"));
        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());
        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());
        assertEquals(OrderStatus.FAILED, order.getStatus());
        assertTrue(cancellationOrder.isEmpty());
    }

    @Test
    void shouldNotMarkStepCancelledWhenCancelRequestFails() {
        CompensationFailure result = orchestrateCancellationFailure();

        assertEquals(BookingStatus.CANCELLING, result.hotelStep().getStatus());
        assertEquals(BookingStatus.CONFIRMED, result.flightStep().getStatus());
    }

    @Test
    void shouldNotMarkOrderCancelledWhenCompensationFails() {
        CompensationFailure result = orchestrateCancellationFailure();

        assertEquals(OrderStatus.CANCELLING, result.order().getStatus());
    }

    @Test
    void shouldNotStartLaterStepsAfterFailure() {
        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL,
                BookingType.INSURANCE,
                BookingType.TRANSFER
        );
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        BookingStep insuranceStep = order.getBookingSteps().get(2);
        BookingStep transferStep = order.getBookingSteps().get(3);
        stubSuccessfulBooking(flightStep);
        stubFailedBooking(hotelStep);

        service.orchestrate(orderId);

        assertEquals(BookingStatus.CANCELLED, flightStep.getStatus());
        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());
        assertEquals(BookingStatus.PENDING, insuranceStep.getStatus());
        assertEquals(BookingStatus.PENDING, transferStep.getStatus());
        assertTrue(clients.get(BookingType.INSURANCE).requests().isEmpty());
        assertTrue(clients.get(BookingType.TRANSFER).requests().isEmpty());
    }

    @Test
    void shouldPreserveConfirmedFlightWhenHotelFailsWithPartialCompensationEnabled() {
        service.setPartialCompensationEnabled(true);

        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL,
                BookingType.INSURANCE
        );
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        BookingStep insuranceStep = order.getBookingSteps().get(2);
        UUID flightExternalId = stubSuccessfulBooking(flightStep);
        stubFailedBooking(hotelStep);

        service.orchestrate(orderId);

        // FLIGHT remains CONFIRMED and is NOT compensated
        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());
        assertEquals(flightExternalId.toString(), flightStep.getExternalId());
        assertTrue(clients.get(BookingType.FLIGHT).cancellationRequests().isEmpty());

        // HOTEL is FAILED
        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());

        // Order is FAILED (NOT CANCELLED)
        assertEquals(OrderStatus.FAILED, order.getStatus());

        // INSURANCE remains PENDING
        assertEquals(BookingStatus.PENDING, insuranceStep.getStatus());
        assertTrue(clients.get(BookingType.INSURANCE).requests().isEmpty());
    }

    @Test
    void shouldResumeOrchestrationFromFailedStatusAndCompleteOrder() {
        service.setPartialCompensationEnabled(true);

        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL
        );
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        UUID flightExternalId = stubSuccessfulBooking(flightStep);
        stubFailedBooking(hotelStep);

        // 1. Initial attempt: hotel fails, order in FAILED, flight is preserved
        service.orchestrate(orderId);
        assertEquals(OrderStatus.FAILED, order.getStatus());
        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());
        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());

        // 2. User replaces hotel with alternative hotel
        UUID newHotelResourceId = UUID.randomUUID();
        order.replaceBookingStep(hotelStep.getId(), newHotelResourceId, null, null);
        assertEquals(BookingStatus.PENDING, hotelStep.getStatus());
        assertEquals(newHotelResourceId, hotelStep.getResourceId());

        // 3. Stub successful booking for new hotel
        UUID newHotelExternalId = stubSuccessfulBooking(hotelStep);

        // 4. Re-orchestrate (resume) order
        service.orchestrate(orderId);

        // FLIGHT was not re-booked (only 1 booking request in history)
        assertEquals(1, clients.get(BookingType.FLIGHT).requests().size());
        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());

        // HOTEL is successfully confirmed
        assertEquals(BookingStatus.CONFIRMED, hotelStep.getStatus());
        assertEquals(newHotelExternalId.toString(), hotelStep.getExternalId());

        // Order is now COMPLETED
        assertEquals(OrderStatus.COMPLETED, order.getStatus());
    }

    @Test
    void shouldPerformFullCompensationWhenFlightFailsWithPartialCompensationEnabled() {
        service.setPartialCompensationEnabled(true);

        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL
        );
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        stubFailedBooking(flightStep);

        service.orchestrate(orderId);

        // Flight failure must trigger full compensation and mark order CANCELLED
        assertEquals(BookingStatus.FAILED, flightStep.getStatus());
        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @Test
    void shouldRejectOrchestrateWhenOrderIsAlreadyProcessingWhileRecoverResumes() {
        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL);
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);

        order.startProcessing();
        BookingStep startedFlight = order.startNextBookingStep().orElseThrow();
        startedFlight.confirm(UUID.randomUUID().toString());

        // Calling orchestrate() directly on a PROCESSING order must fail with 409 InvalidStateTransitionException
        assertThrows(
                com.tamada.travel.orchestrator.exception.InvalidStateTransitionException.class,
                () -> service.orchestrate(orderId)
        );

        // Calling recover() safely resumes and completes remaining steps
        stubSuccessfulBooking(hotelStep);
        CompositeOrder recovered = service.recover(orderId);
        assertEquals(OrderStatus.COMPLETED, recovered.getStatus());
        assertEquals(BookingStatus.CONFIRMED, hotelStep.getStatus());
    }

    @Test
    void shouldRecordRecoveryWhenRestartingInterruptedStep() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep flight = order.getBookingSteps().getFirst();
        order.startProcessing();
        order.startNextBookingStep().orElseThrow();
        stubSuccessfulBooking(flight);

        service.recover(orderId);

        assertEquals(OrderStatus.COMPLETED, order.getStatus());
        var recovery = order.getOperationHistory().stream()
                .filter(operation -> operation.getOperationType().equals("ORDER_RECOVERY"))
                .toList();
        assertEquals(1, recovery.size());
        assertEquals("Возобновили бронирование после перерыва.", recovery.getFirst().getUserMessage());
        assertTrue(order.getOperationHistory().stream()
                .noneMatch(operation -> operation.getOperationType().equals("ORDER_PROCESSING")));
    }

    @Test
    void shouldResumeCompletedOrderWithAddedServiceWithoutRebookingFlight() {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        BookingStep flight = order.getBookingSteps().getFirst();
        order.startProcessing();
        order.startNextBookingStep().orElseThrow().confirm(UUID.randomUUID().toString());
        order.complete();
        BookingStep hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());
        ReflectionTestUtils.setField(hotel, "id", UUID.randomUUID());
        hotel.markSkipped("Previous attempt", "Skipped");
        stubSuccessfulBooking(hotel);

        service.orchestrate(orderId);

        assertEquals(OrderStatus.COMPLETED, order.getStatus());
        assertEquals(BookingStatus.CONFIRMED, flight.getStatus());
        assertEquals(BookingStatus.CONFIRMED, hotel.getStatus());
        assertTrue(clients.get(BookingType.FLIGHT).requests().isEmpty());
        var resumed = order.getOperationHistory().stream()
                .filter(operation -> operation.getOperationType().equals("ORDER_RESUMED"))
                .toList();
        assertEquals(1, resumed.size());
        assertEquals("Начали бронировать добавленные услуги.", resumed.getFirst().getUserMessage());
    }

    @Test
    void shouldFailAllFailedStepsInParallelBatchWithoutLeavingAnyStepProcessing() {
        service.setParallelStepsEnabled(true);
        service.setPartialCompensationEnabled(false);

        CompositeOrder order = createOrder(BookingType.FLIGHT, BookingType.HOTEL, BookingType.INSURANCE);
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        BookingStep insuranceStep = order.getBookingSteps().get(2);

        UUID flightExtId = stubSuccessfulBooking(flightStep);
        stubFailedBooking(hotelStep);
        stubFailedBooking(insuranceStep);

        service.orchestrate(orderId);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
        assertEquals(BookingStatus.CANCELLED, flightStep.getStatus());
        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());
        assertEquals(BookingStatus.FAILED, insuranceStep.getStatus());
        assertEquals(List.of(flightExtId),
                clients.get(BookingType.FLIGHT).cancellationRequests().stream().map(CancelBookingRequest::bookingId).toList());
    }

    private PartialFailure orchestratePartialFailure() {
        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL,
                BookingType.INSURANCE,
                BookingType.TRANSFER
        );
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        BookingStep insuranceStep = order.getBookingSteps().get(2);
        BookingStep transferStep = order.getBookingSteps().get(3);
        UUID flightExternalId = stubSuccessfulBooking(flightStep);
        UUID hotelExternalId = stubSuccessfulBooking(hotelStep);
        stubExternalFailure(
                insuranceStep,
                HttpStatus.CONFLICT,
                ExternalBookingErrorType.RESOURCE_UNAVAILABLE
        );

        service.orchestrate(orderId);

        return new PartialFailure(
                order,
                flightStep,
                hotelStep,
                insuranceStep,
                transferStep,
                flightExternalId,
                hotelExternalId
        );
    }

    private CompensationFailure orchestrateCancellationFailure() {
        CompositeOrder order = createOrder(
                BookingType.FLIGHT,
                BookingType.HOTEL,
                BookingType.INSURANCE
        );
        BookingStep flightStep = order.getBookingSteps().get(0);
        BookingStep hotelStep = order.getBookingSteps().get(1);
        BookingStep insuranceStep = order.getBookingSteps().get(2);
        stubSuccessfulBooking(flightStep);
        stubSuccessfulBooking(hotelStep);
        stubExternalFailure(
                insuranceStep,
                HttpStatus.CONFLICT,
                ExternalBookingErrorType.RESOURCE_UNAVAILABLE
        );
        ExternalBookingException cancellationFailure = new ExternalBookingException(
                HttpStatus.NOT_FOUND,
                BookingType.HOTEL,
                ExternalBookingErrorType.NOT_FOUND,
                "External booking not found",
                "/api/v1/hotel/cancel",
                null
        );
        clients.get(BookingType.HOTEL).respondToCancellationWith(request -> {
            throw cancellationFailure;
        });

        ExternalBookingException thrown = assertThrows(
                ExternalBookingException.class,
                () -> service.orchestrate(orderId)
        );

        assertSame(cancellationFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertTrue(clients.get(BookingType.FLIGHT)
                .cancellationRequests().isEmpty());
        return new CompensationFailure(order, flightStep, hotelStep);
    }

    private CompositeOrder orchestrateExternalFailure(
            HttpStatus status,
            ExternalBookingErrorType errorType
    ) {
        CompositeOrder order = createOrder(BookingType.FLIGHT);
        stubExternalFailure(order.getBookingSteps().getFirst(), status, errorType);

        service.orchestrate(orderId);
        return order;
    }

    private void stubExternalFailure(
            BookingStep step,
            HttpStatus status,
            ExternalBookingErrorType errorType
    ) {
        clients.get(step.getType()).respondWith(request -> {
            throw new ExternalBookingException(
                    status,
                    step.getType(),
                    errorType,
                    "External booking failed",
                    "/api/v1/flight/book",
                    null
            );
        });
    }

    private CompositeOrder createOrder(BookingType... types) {
        CompositeOrder order = CompositeOrder.create();
        ReflectionTestUtils.setField(order, "id", orderId);

        for (BookingType type : types) {
            order.addBookingStep(type, UUID.randomUUID());
            BookingStep step = order.getBookingSteps().getLast();
            ReflectionTestUtils.setField(step, "id", UUID.randomUUID());
        }

        storedOrder = order;
        return order;
    }

    private UUID stubSuccessfulBooking(BookingStep step) {
        UUID externalBookingId = UUID.randomUUID();
        clients.get(step.getType()).respondWith(request -> new BookingResponse(
                externalBookingId,
                step.getId(),
                "CONFIRMED",
                Instant.parse("2026-10-17T10:00:00Z")
        ));
        return externalBookingId;
    }

    private RuntimeException stubFailedBooking(BookingStep step) {
        RuntimeException exception = new RuntimeException("Booking failed");
        clients.get(step.getType()).respondWith(request -> {
            throw exception;
        });
        return exception;
    }

    private CompositeOrderRepository createRepository() {
        return (CompositeOrderRepository) Proxy.newProxyInstance(
                CompositeOrderRepository.class.getClassLoader(),
                new Class<?>[]{CompositeOrderRepository.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("findById")) {
                        return Optional.ofNullable(storedOrder);
                    }
                    throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private record PartialFailure(
            CompositeOrder order,
            BookingStep flightStep,
            BookingStep hotelStep,
            BookingStep insuranceStep,
            BookingStep transferStep,
            UUID flightExternalId,
            UUID hotelExternalId
    ) {
    }

    private record CompensationFailure(
            CompositeOrder order,
            BookingStep flightStep,
            BookingStep hotelStep
    ) {
    }

    private static class MockBookingClient implements BookingClient {

        private final BookingType type;
        private final List<BookingType> invocationOrder;
        private final List<BookingType> cancellationOrder;
        private final List<BookingRequest> requests = new ArrayList<>();
        private final List<CancelBookingRequest> cancellationRequests =
                new ArrayList<>();
        private Function<BookingRequest, BookingResponse> response;
        private Function<CancelBookingRequest, CancelBookingResponse>
                cancellationResponse;

        private MockBookingClient(
                BookingType type,
                List<BookingType> invocationOrder,
                List<BookingType> cancellationOrder
        ) {
            this.type = type;
            this.invocationOrder = invocationOrder;
            this.cancellationOrder = cancellationOrder;
            this.cancellationResponse = request -> new CancelBookingResponse(
                    request.bookingId(),
                    "CANCELLED",
                    Instant.parse("2026-10-17T11:00:00Z")
            );
        }

        @Override
        public BookingType type() {
            return type;
        }

        @Override
        public BookingResponse book(BookingRequest request) {
            invocationOrder.add(type);
            requests.add(request);
            if (response == null) {
                throw new IllegalStateException("Booking response is not configured");
            }
            return response.apply(request);
        }

        @Override
        public CancelBookingResponse cancel(CancelBookingRequest request) {
            cancellationOrder.add(type);
            cancellationRequests.add(request);
            return cancellationResponse.apply(request);
        }

        private void respondWith(Function<BookingRequest, BookingResponse> response) {
            this.response = response;
        }

        private void respondToCancellationWith(
                Function<CancelBookingRequest, CancelBookingResponse> response
        ) {
            this.cancellationResponse = response;
        }

        private List<BookingRequest> requests() {
            return requests;
        }

        private List<CancelBookingRequest> cancellationRequests() {
            return cancellationRequests;
        }
    }

    private static class NoOpTransactionManager implements PlatformTransactionManager {
        private int transactions;
        private boolean active;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            transactions++;
            active = true;
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            active = false;
        }

        @Override
        public void rollback(TransactionStatus status) {
            active = false;
        }
    }
}
