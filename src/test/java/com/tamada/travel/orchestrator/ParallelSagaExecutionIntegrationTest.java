package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.client.BookingClient;
import com.tamada.travel.orchestrator.client.BookingClientRegistry;
import com.tamada.travel.orchestrator.client.RestBookingClient;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.BookingOrchestrationService;
import com.tamada.travel.orchestrator.service.error.StepErrorMapper;
import com.tamada.travel.orchestrator.service.error.UserErrorMessageResolver;
import com.tamada.travel.orchestrator.service.orchestration.SagaCompensator;
import com.tamada.travel.orchestrator.service.orchestration.SagaExecutionLock;
import com.tamada.travel.orchestrator.service.orchestration.StepExecutor;
import com.tamada.travel.orchestrator.service.orchestration.StepResponseValidator;
import com.tamada.travel.orchestrator.service.sse.LocalOrderEventBroadcaster;
import com.tamada.travel.orchestrator.service.sse.OrderSseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Интеграционный тест фазово-параллельного выполнения независимых услуг саги:
 * Проверяет, что при включенном флаге parallelStepsEnabled:
 * 1. Авиабилеты (FLIGHT) бронируются первыми (якорь путешествия).
 * 2. После подтверждения перелетов независимые услуги (HOTEL, INSURANCE, TRANSFER)
 *    бронируются одновременно в рамках параллельной фазы.
 * 3. Заказ успешно переходит в статус COMPLETED.
 */
class ParallelSagaExecutionIntegrationTest {

    private final UUID orderId = UUID.randomUUID();
    private final Map<BookingType, ExternalServiceMock> services = new EnumMap<>(BookingType.class);

    private CompositeOrder storedOrder;
    private BookingOrchestrationService orchestrationService;

    @BeforeEach
    void setUp() {
        services.clear();
        UserErrorMessageResolver errorResolver = new UserErrorMessageResolver();
        OrderSseService sseService = new OrderSseService(new LocalOrderEventBroadcaster());
        JsonMapper jsonMapper = JsonMapper.builder().build();

        List<BookingClient> clients = new ArrayList<>();
        for (BookingType type : BookingType.values()) {
            String serviceName = type.name().toLowerCase();
            String baseUrl = "http://" + serviceName + ".test";
            RestClient.Builder builder = RestClient.builder();
            MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
            clients.add(new RestBookingClient(
                    type,
                    builder,
                    URI.create(baseUrl),
                    "/api/v1/" + serviceName + "/book",
                    "/api/v1/" + serviceName + "/cancel",
                    errorResolver
            ));
            services.put(type, new ExternalServiceMock(baseUrl, server));
        }

        BookingClientRegistry registry = new BookingClientRegistry(clients);
        StepResponseValidator validator = new StepResponseValidator();
        CompositeOrderRepository repository = createRepository();
        TransactionTemplate txTemplate = new TransactionTemplate(new NoOpTransactionManager());

        StepExecutor stepExecutor = new StepExecutor(registry, validator, repository, txTemplate);
        StepErrorMapper stepErrorMapper = new StepErrorMapper(errorResolver, jsonMapper);
        SagaCompensator compensator = new SagaCompensator(
                registry, validator, repository, txTemplate, errorResolver, sseService, stepErrorMapper, null, null, null
        );

        orchestrationService = new BookingOrchestrationService(
                repository,
                txTemplate,
                stepExecutor,
                compensator,
                new SagaExecutionLock(),
                errorResolver,
                sseService,
                stepErrorMapper,
                null,
                null,
                null,
                null,
                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
        );
        orchestrationService.setPartialCompensationEnabled(false);

        // Включаем фазово-параллельное выполнение
        orchestrationService.setParallelStepsEnabled(true);
    }

    @Test
    void shouldExecuteIndependentStepsInParallelAfterFlightConfirmation() {
        UUID flightResource = UUID.randomUUID();
        UUID hotelResource = UUID.randomUUID();
        UUID insuranceResource = UUID.randomUUID();
        UUID transferResource = UUID.randomUUID();

        UUID flightStepId = UUID.randomUUID();
        UUID hotelStepId = UUID.randomUUID();
        UUID insuranceStepId = UUID.randomUUID();
        UUID transferStepId = UUID.randomUUID();

        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, flightResource, new BigDecimal("15000.00")));
        ReflectionTestUtils.setField(flightStep, "id", flightStepId);

        BookingStep hotelStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.HOTEL, hotelResource, new BigDecimal("8000.00")));
        ReflectionTestUtils.setField(hotelStep, "id", hotelStepId);

        BookingStep insuranceStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.INSURANCE, insuranceResource, new BigDecimal("1200.00")));
        ReflectionTestUtils.setField(insuranceStep, "id", insuranceStepId);

        BookingStep transferStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.TRANSFER, transferResource, new BigDecimal("2500.00")));
        ReflectionTestUtils.setField(transferStep, "id", transferStepId);

        expectBookSuccess(BookingType.FLIGHT, flightResource, flightStepId);
        expectBookSuccess(BookingType.HOTEL, hotelResource, hotelStepId);
        expectBookSuccess(BookingType.INSURANCE, insuranceResource, insuranceStepId);
        expectBookSuccess(BookingType.TRANSFER, transferResource, transferStepId);

        CompositeOrder completed = orchestrationService.orchestrate(orderId);

        assertEquals(OrderStatus.COMPLETED, completed.getStatus());
        for (BookingStep step : completed.getBookingSteps()) {
            assertEquals(BookingStatus.CONFIRMED, step.getStatus());
        }
        verifyServices();
    }

    @Test
    void shouldAttachErrorToActualFailedStepIdWhenTransferFailsInParallelBatch() {
        UUID flightResource = UUID.randomUUID();
        UUID hotelResource = UUID.randomUUID();
        UUID insuranceResource = UUID.randomUUID();
        UUID transferResource = UUID.randomUUID();

        UUID flightStepId = UUID.randomUUID();
        UUID hotelStepId = UUID.randomUUID();
        UUID insuranceStepId = UUID.randomUUID();
        UUID transferStepId = UUID.randomUUID();

        UUID flightExtId = UUID.randomUUID();
        UUID hotelExtId = UUID.randomUUID();
        UUID insuranceExtId = UUID.randomUUID();

        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, flightResource, new BigDecimal("15000.00")));
        ReflectionTestUtils.setField(flightStep, "id", flightStepId);
        BookingStep hotelStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.HOTEL, hotelResource, new BigDecimal("8000.00")));
        ReflectionTestUtils.setField(hotelStep, "id", hotelStepId);
        BookingStep insuranceStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.INSURANCE, insuranceResource, new BigDecimal("1200.00")));
        ReflectionTestUtils.setField(insuranceStep, "id", insuranceStepId);
        BookingStep transferStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.TRANSFER, transferResource, new BigDecimal("2500.00")));
        ReflectionTestUtils.setField(transferStep, "id", transferStepId);

        expectBookSuccess(BookingType.FLIGHT, flightResource, flightStepId, flightExtId);
        expectBookSuccess(BookingType.HOTEL, hotelResource, hotelStepId, hotelExtId);
        expectBookSuccess(BookingType.INSURANCE, insuranceResource, insuranceStepId, insuranceExtId);
        expectBookError(BookingType.TRANSFER, HttpStatus.CONFLICT, "Transfer unavailable");

        expectCancelSuccess(BookingType.INSURANCE, insuranceExtId);
        expectCancelSuccess(BookingType.HOTEL, hotelExtId);
        expectCancelSuccess(BookingType.FLIGHT, flightExtId);

        CompositeOrder result = orchestrationService.orchestrate(orderId);

        assertEquals(OrderStatus.CANCELLED, result.getStatus());

        assertEquals(BookingStatus.FAILED, transferStep.getStatus());
        assertEquals("RESOURCE_UNAVAILABLE", transferStep.getErrorCode());
        assertNotNull(transferStep.getErrorMessage());
        assertNotNull(transferStep.getUserMessage());
        assertNotNull(transferStep.getErrorDetails());
        assertTrue(transferStep.getErrorDetails().contains("/api/v1/transfer/book"));

        // Ошибка не должна попадать на соседние шаги параллельной фазы (например, HOTEL)
        assertEquals(BookingStatus.CANCELLED, hotelStep.getStatus());
        assertNull(hotelStep.getErrorCode());
        assertNull(hotelStep.getErrorMessage());
        assertNull(hotelStep.getErrorDetails());

        assertEquals(BookingStatus.CANCELLED, insuranceStep.getStatus());
        assertNull(insuranceStep.getErrorCode());
        assertEquals(BookingStatus.CANCELLED, flightStep.getStatus());

        var failedHistory = result.getOperationHistory().stream()
                .filter(h -> "BOOK".equals(h.getOperationType()) && "FAILED".equals(h.getStatus()))
                .toList();
        assertEquals(1, failedHistory.size());
        assertEquals(transferStepId, failedHistory.getFirst().getBookingStep().getId());
        assertEquals(BookingType.TRANSFER, failedHistory.getFirst().getBookingType());

        verifyServices();
    }

    @Test
    void shouldPreserveConfirmedGroundStepsAndAttachErrorToFailedHotelStepId() {
        orchestrationService.setPartialCompensationEnabled(true);

        UUID flightResource = UUID.randomUUID();
        UUID hotelResource = UUID.randomUUID();
        UUID insuranceResource = UUID.randomUUID();
        UUID transferResource = UUID.randomUUID();

        UUID flightStepId = UUID.randomUUID();
        UUID hotelStepId = UUID.randomUUID();
        UUID insuranceStepId = UUID.randomUUID();
        UUID transferStepId = UUID.randomUUID();

        UUID flightExtId = UUID.randomUUID();
        UUID insuranceExtId = UUID.randomUUID();
        UUID transferExtId = UUID.randomUUID();

        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, flightResource, new BigDecimal("15000.00")));
        ReflectionTestUtils.setField(flightStep, "id", flightStepId);
        BookingStep hotelStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.HOTEL, hotelResource, new BigDecimal("8000.00")));
        ReflectionTestUtils.setField(hotelStep, "id", hotelStepId);
        BookingStep insuranceStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.INSURANCE, insuranceResource, new BigDecimal("1200.00")));
        ReflectionTestUtils.setField(insuranceStep, "id", insuranceStepId);
        BookingStep transferStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.TRANSFER, transferResource, new BigDecimal("2500.00")));
        ReflectionTestUtils.setField(transferStep, "id", transferStepId);

        expectBookSuccess(BookingType.FLIGHT, flightResource, flightStepId, flightExtId);
        expectBookError(BookingType.HOTEL, HttpStatus.CONFLICT, "No rooms available");
        expectBookSuccess(BookingType.INSURANCE, insuranceResource, insuranceStepId, insuranceExtId);
        expectBookSuccess(BookingType.TRANSFER, transferResource, transferStepId, transferExtId);

        CompositeOrder result = orchestrationService.orchestrate(orderId);

        assertEquals(OrderStatus.FAILED, result.getStatus());
        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());
        assertEquals("RESOURCE_UNAVAILABLE", hotelStep.getErrorCode());
        assertTrue(hotelStep.getErrorDetails().contains("/api/v1/hotel/book"));

        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());
        assertEquals(BookingStatus.CONFIRMED, insuranceStep.getStatus());
        assertEquals(BookingStatus.CONFIRMED, transferStep.getStatus());
        assertNull(insuranceStep.getErrorCode());
        assertNull(transferStep.getErrorCode());

        var failedHistory = result.getOperationHistory().stream()
                .filter(h -> "BOOK".equals(h.getOperationType()) && "FAILED".equals(h.getStatus()))
                .toList();
        assertEquals(1, failedHistory.size());
        assertEquals(hotelStepId, failedHistory.getFirst().getBookingStep().getId());

        verifyServices();
    }

    @Test
    void shouldAttachDistinctErrorsToEachFailedStepIdWhenMultipleParallelStepsFail() {
        UUID flightResource = UUID.randomUUID();
        UUID hotelResource = UUID.randomUUID();
        UUID insuranceResource = UUID.randomUUID();
        UUID transferResource = UUID.randomUUID();

        UUID flightStepId = UUID.randomUUID();
        UUID hotelStepId = UUID.randomUUID();
        UUID insuranceStepId = UUID.randomUUID();
        UUID transferStepId = UUID.randomUUID();

        UUID flightExtId = UUID.randomUUID();
        UUID insuranceExtId = UUID.randomUUID();

        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, flightResource, new BigDecimal("15000.00")));
        ReflectionTestUtils.setField(flightStep, "id", flightStepId);
        BookingStep hotelStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.HOTEL, hotelResource, new BigDecimal("8000.00")));
        ReflectionTestUtils.setField(hotelStep, "id", hotelStepId);
        BookingStep insuranceStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.INSURANCE, insuranceResource, new BigDecimal("1200.00")));
        ReflectionTestUtils.setField(insuranceStep, "id", insuranceStepId);
        BookingStep transferStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.TRANSFER, transferResource, new BigDecimal("2500.00")));
        ReflectionTestUtils.setField(transferStep, "id", transferStepId);

        expectBookSuccess(BookingType.FLIGHT, flightResource, flightStepId, flightExtId);
        expectBookError(BookingType.HOTEL, HttpStatus.CONFLICT, "No rooms available");
        expectBookSuccess(BookingType.INSURANCE, insuranceResource, insuranceStepId, insuranceExtId);
        expectBookError(BookingType.TRANSFER, HttpStatus.BAD_REQUEST, "Invalid route");

        expectCancelSuccess(BookingType.INSURANCE, insuranceExtId);
        expectCancelSuccess(BookingType.FLIGHT, flightExtId);

        CompositeOrder result = orchestrationService.orchestrate(orderId);

        assertEquals(OrderStatus.CANCELLED, result.getStatus());

        assertEquals(BookingStatus.FAILED, hotelStep.getStatus());
        assertEquals("RESOURCE_UNAVAILABLE", hotelStep.getErrorCode());
        assertTrue(hotelStep.getErrorDetails().contains("/api/v1/hotel/book"));

        assertEquals(BookingStatus.FAILED, transferStep.getStatus());
        assertEquals("VALIDATION_ERROR", transferStep.getErrorCode());
        assertTrue(transferStep.getErrorDetails().contains("/api/v1/transfer/book"));

        assertEquals(BookingStatus.CANCELLED, insuranceStep.getStatus());
        assertEquals(BookingStatus.CANCELLED, flightStep.getStatus());

        var failedHistory = result.getOperationHistory().stream()
                .filter(h -> "BOOK".equals(h.getOperationType()) && "FAILED".equals(h.getStatus()))
                .toList();
        assertEquals(2, failedHistory.size());
        assertTrue(failedHistory.stream().anyMatch(h -> hotelStepId.equals(h.getBookingStep().getId())
                && "RESOURCE_UNAVAILABLE".equals(h.getErrorCode())));
        assertTrue(failedHistory.stream().anyMatch(h -> transferStepId.equals(h.getBookingStep().getId())
                && "VALIDATION_ERROR".equals(h.getErrorCode())));

        verifyServices();
    }

    private void expectBookSuccess(BookingType type, UUID resourceId, UUID stepId) {
        expectBookSuccess(type, resourceId, stepId, UUID.randomUUID());
    }

    private void expectBookSuccess(BookingType type, UUID resourceId, UUID stepId, UUID externalBookingId) {
        ExternalServiceMock mock = services.get(type);
        mock.server.expect(ExpectedCount.once(), requestTo(mock.baseUrl + "/api/v1/" + type.name().toLowerCase() + "/book"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(
                        """
                        {
                          "id": "%s",
                          "resourceId": "%s",
                          "bookingReference": "%s",
                          "status": "CONFIRMED"
                        }
                        """.formatted(externalBookingId, resourceId, stepId),
                        MediaType.APPLICATION_JSON));
    }

    private void expectBookError(BookingType type, HttpStatus status, String message) {
        ExternalServiceMock mock = services.get(type);
        mock.server.expect(ExpectedCount.once(), requestTo(mock.baseUrl + "/api/v1/" + type.name().toLowerCase() + "/book"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(status)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {
                                  "statusCode": %d,
                                  "error": "%s",
                                  "message": "%s",
                                  "path": "/api/v1/%s/book",
                                  "timestamp": "2026-12-01T10:00:00Z"
                                }
                                """.formatted(status.value(), status.getReasonPhrase(), message, type.name().toLowerCase())));
    }

    private void expectCancelSuccess(BookingType type, UUID externalBookingId) {
        ExternalServiceMock mock = services.get(type);
        mock.server.expect(ExpectedCount.once(), requestTo(mock.baseUrl + "/api/v1/" + type.name().toLowerCase() + "/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(
                        """
                        {
                          "id": "%s",
                          "status": "CANCELLED",
                          "timestamp": "2026-12-01T10:05:00Z"
                        }
                        """.formatted(externalBookingId),
                        MediaType.APPLICATION_JSON));
    }

    private void verifyServices() {
        for (ExternalServiceMock mock : services.values()) {
            mock.server.verify();
        }
    }

    private CompositeOrderRepository createRepository() {
        return (CompositeOrderRepository) Proxy.newProxyInstance(
                CompositeOrderRepository.class.getClassLoader(),
                new Class<?>[]{CompositeOrderRepository.class},
                (proxy, method, args) -> {
                    String methodName = method.getName();
                    if ("findById".equals(methodName)) {
                        return Optional.ofNullable(storedOrder);
                    }
                    if ("save".equals(methodName)) {
                        storedOrder = (CompositeOrder) args[0];
                        return storedOrder;
                    }
                    return null;
                });
    }

    private static class ExternalServiceMock {
        private final String baseUrl;
        private final MockRestServiceServer server;

        private ExternalServiceMock(String baseUrl, MockRestServiceServer server) {
            this.baseUrl = baseUrl;
            this.server = server;
        }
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
}
