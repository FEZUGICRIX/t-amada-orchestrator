package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.client.BookingClient;
import com.tamada.travel.orchestrator.client.BookingClientRegistry;
import com.tamada.travel.orchestrator.client.RestBookingClient;
import com.tamada.travel.orchestrator.controller.CompositeOrderController;
import com.tamada.travel.orchestrator.exception.GlobalExceptionHandler;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.BookingOrchestrationService;
import com.tamada.travel.orchestrator.service.CompositeOrderService;
import com.tamada.travel.orchestrator.service.error.StepErrorMapper;
import com.tamada.travel.orchestrator.service.error.UserErrorMessageResolver;
import com.tamada.travel.orchestrator.service.mapper.OrderMapper;
import com.tamada.travel.orchestrator.service.orchestration.SagaCompensator;
import com.tamada.travel.orchestrator.service.orchestration.SagaExecutionLock;
import com.tamada.travel.orchestrator.service.orchestration.StepExecutor;
import com.tamada.travel.orchestrator.service.orchestration.StepResponseValidator;
import com.tamada.travel.orchestrator.service.sse.LocalOrderEventBroadcaster;
import com.tamada.travel.orchestrator.service.sse.OrderSseService;
import com.tamada.travel.orchestrator.service.validation.OrderValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PriceConfirmationIntegrationTest {

    private final UUID orderId = UUID.randomUUID();
    private final Map<BookingType, ExternalServiceMock> services = new EnumMap<>(BookingType.class);

    private CompositeOrder storedOrder;
    private BookingOrchestrationService orchestrationService;
    private MockMvc mockMvc;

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

        SagaExecutionLock sagaLock = new SagaExecutionLock();
        orchestrationService = new BookingOrchestrationService(
                repository,
                txTemplate,
                stepExecutor,
                compensator,
                sagaLock,
                errorResolver,
                sseService,
                stepErrorMapper,
                null,
                null,
                null,
                null,
                Runnable::run
        );

        CompositeOrderService orderService = new CompositeOrderService(
                repository,
                orchestrationService,
                null,
                new OrderValidator(),
                new OrderMapper(jsonMapper),
                null,
                sseService,
                Runnable::run,
                compensator,
                sagaLock,
                txTemplate
        );

        CompositeOrderController controller = new CompositeOrderController(orderService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void shouldPauseSagaWhenSupplierChangesPriceAndCompleteAfterUserConfirms() throws Exception {
        UUID flightId = UUID.randomUUID();
        UUID hotelId = UUID.randomUUID();
        UUID insuranceId = UUID.randomUUID();

        // 1. Create order via HTTP with INSURANCE (BASIC, 6 days, 2 passengers -> 900.00)
        // Base price = 10000 + 9100 + 900 = 20000.00, serviceFee (0.67%) = 134.00, total = 20134.00
        mockMvc.perform(post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "bookings": [
                                    {
                                      "type": "FLIGHT",
                                      "resourceId": "%s",
                                      "price": 10000.00,
                                      "departureDate": "2026-12-10",
                                      "arrivalDate": "2026-12-10"
                                    },
                                    {
                                      "type": "HOTEL",
                                      "resourceId": "%s",
                                      "price": 9100.00,
                                      "checkIn": "2026-12-10",
                                      "checkOut": "2026-12-16",
                                      "rooms": [
                                        {
                                          "roomId": "10000000-0000-4000-8000-000000000001",
                                          "category": "Стандарт",
                                          "tariff": "Базовый",
                                          "price": 9100.00,
                                          "quantity": 1
                                        }
                                      ]
                                    },
                                    {
                                      "type": "INSURANCE",
                                      "resourceId": "%s",
                                      "insurancePlan": "BASIC",
                                      "price": 900.00
                                    }
                                  ],
                                  "passengers": [
                                    {
                                      "type": "ADULT",
                                      "first_name": "Иван",
                                      "last_name": "Иванов",
                                      "birth_date": "1990-01-01",
                                      "citizenship": "Россия",
                                      "document_type": "Паспорт РФ",
                                      "document_number": "4510 123456"
                                    },
                                    {
                                      "type": "ADULT",
                                      "first_name": "Мария",
                                      "last_name": "Иванова",
                                      "birth_date": "1992-02-02",
                                      "citizenship": "Россия",
                                      "document_type": "Паспорт РФ",
                                      "document_number": "4510 654321"
                                    }
                                  ]
                                }
                                """.formatted(flightId, hotelId, insuranceId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.basePrice").value(20000.00))
                .andExpect(jsonPath("$.serviceFee").value(134.00))
                .andExpect(jsonPath("$.totalPrice").value(20134.00));

        BookingStep flightStep = storedOrder.getBookingSteps().get(0);
        BookingStep hotelStep = storedOrder.getBookingSteps().get(1);
        BookingStep insuranceStep = storedOrder.getBookingSteps().get(2);

        // 2. FLIGHT confirms with expected price, HOTEL confirms with CHANGED price (10100.00 instead of 9100.00)
        // INSURANCE must NOT be called yet because saga pauses for user confirmation
        expectBookResponse(flightStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("10000.00"));
        expectBookResponse(hotelStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("10100.00"));

        mockMvc.perform(post("/api/v1/orders/{id}/start", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_USER_CONFIRMATION"))
                .andExpect(jsonPath("$.basePrice").value(20000.00))
                .andExpect(jsonPath("$.proposedBasePrice").value(21000.00))
                .andExpect(jsonPath("$.proposedServiceFee").value(140.70))
                .andExpect(jsonPath("$.proposedTotalPrice").value(21140.70))
                .andExpect(jsonPath("$.bookingSteps[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$.bookingSteps[1].status").value("AWAITING_PRICE_CONFIRMATION"))
                .andExpect(jsonPath("$.bookingSteps[1].price").value(9100.00))
                .andExpect(jsonPath("$.bookingSteps[1].proposedPrice").value(10100.00))
                .andExpect(jsonPath("$.bookingSteps[2].status").value("PENDING"));

        // Attempting to /start again without confirming price must return 409 Conflict
        mockMvc.perform(post("/api/v1/orders/{id}/start", orderId))
                .andExpect(status().isConflict());

        // 3. Confirm price change -> HOTEL becomes CONFIRMED at 10100.00, INSURANCE books at 900.00 -> COMPLETED
        expectBookResponse(insuranceStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("900.00"));

        mockMvc.perform(post("/api/v1/orders/{id}/confirm-price", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.basePrice").value(21000.00))
                .andExpect(jsonPath("$.serviceFee").value(140.70))
                .andExpect(jsonPath("$.totalPrice").value(21140.70))
                .andExpect(jsonPath("$.bookingSteps[1].status").value("CONFIRMED"))
                .andExpect(jsonPath("$.bookingSteps[1].price").value(10100.00))
                .andExpect(jsonPath("$.bookingSteps[1].previousPrice").value(9100.00))
                .andExpect(jsonPath("$.bookingSteps[2].status").value("CONFIRMED"));

        assertNull(hotelStep.getProposedPrice());
        verifyExternalServers();
    }

    @Test
    void shouldPauseLastStepPriceChangeAndCompensateHeldBookingsWhenUserRejects() throws Exception {
        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")));
        ReflectionTestUtils.setField(flightStep, "id", UUID.randomUUID());
        BookingStep insuranceStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.INSURANCE, UUID.randomUUID(), new BigDecimal("900.00")));
        ReflectionTestUtils.setField(insuranceStep, "id", UUID.randomUUID());

        UUID flightExtId = UUID.randomUUID();
        UUID insuranceExtId = UUID.randomUUID();

        // Register expectations upfront before any requests are sent to MockRestServiceServer
        expectBookResponse(flightStep, flightExtId, "CONFIRMED", new BigDecimal("10000.00"));
        expectBookResponse(insuranceStep, insuranceExtId, "CONFIRMED", new BigDecimal("1200.00"));
        expectCancelSuccess(insuranceStep, insuranceExtId);
        expectCancelSuccess(flightStep, flightExtId);

        mockMvc.perform(post("/api/v1/orders/{id}/start", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_USER_CONFIRMATION"))
                .andExpect(jsonPath("$.bookingSteps[1].status").value("AWAITING_PRICE_CONFIRMATION"))
                .andExpect(jsonPath("$.bookingSteps[1].proposedPrice").value(1200.00));

        assertEquals(OrderStatus.AWAITING_USER_CONFIRMATION, storedOrder.getStatus());

        // User rejects price change -> both INSURANCE (held extId) and FLIGHT (CONFIRMED) are compensated
        mockMvc.perform(post("/api/v1/orders/{id}/reject-price", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.bookingSteps[0].status").value("CANCELLED"))
                .andExpect(jsonPath("$.bookingSteps[1].status").value("CANCELLED"));

        assertTrue(storedOrder.getOperationHistory().stream()
                .anyMatch(h -> "PRICE_CHANGE_REJECTED".equals(h.getOperationType())));
        verifyExternalServers();
    }

    @Test
    void shouldHandlePriceChangedStatusWithoutExternalIdAndRebookOnConfirm() throws Exception {
        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")));
        ReflectionTestUtils.setField(flightStep, "id", UUID.randomUUID());
        BookingStep hotelStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("8000.00")));
        ReflectionTestUtils.setField(hotelStep, "id", UUID.randomUUID());

        expectBookResponse(flightStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("10000.00"));
        expectBookResponse(hotelStep, null, "PRICE_CHANGED", new BigDecimal("9500.00"));
        // When user confirms, since externalId was null, hotelStep transitions to PENDING and is booked at 9500.00
        expectBookResponse(hotelStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("9500.00"));

        mockMvc.perform(post("/api/v1/orders/{id}/start", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_USER_CONFIRMATION"))
                .andExpect(jsonPath("$.bookingSteps[1].status").value("AWAITING_PRICE_CONFIRMATION"))
                .andExpect(jsonPath("$.bookingSteps[1].proposedPrice").value(9500.00));

        mockMvc.perform(post("/api/v1/orders/{id}/confirm-price", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.basePrice").value(19500.00))
                .andExpect(jsonPath("$.serviceFee").value(130.65))
                .andExpect(jsonPath("$.totalPrice").value(19630.65))
                .andExpect(jsonPath("$.bookingSteps[1].status").value("CONFIRMED"));

        verifyExternalServers();
    }

    @Test
    void shouldPauseInParallelExecutionWhenSupplierChangesPrice() {
        orchestrationService.setParallelStepsEnabled(true);
        storedOrder = CompositeOrder.create();
        ReflectionTestUtils.setField(storedOrder, "id", orderId);
        BookingStep flightStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")));
        ReflectionTestUtils.setField(flightStep, "id", UUID.randomUUID());
        BookingStep hotelStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), new BigDecimal("8000.00")));
        ReflectionTestUtils.setField(hotelStep, "id", UUID.randomUUID());
        BookingStep insuranceStep = SupplierTestData.prepare(storedOrder.addBookingStep(BookingType.INSURANCE, UUID.randomUUID(), new BigDecimal("900.00")));
        ReflectionTestUtils.setField(insuranceStep, "id", UUID.randomUUID());

        expectBookResponse(flightStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("10000.00"));
        expectBookResponse(hotelStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("9500.00"));
        expectBookResponse(insuranceStep, UUID.randomUUID(), "CONFIRMED", new BigDecimal("900.00"));

        CompositeOrder paused = orchestrationService.orchestrate(orderId);
        assertEquals(OrderStatus.AWAITING_USER_CONFIRMATION, paused.getStatus());
        assertEquals(BookingStatus.CONFIRMED, flightStep.getStatus());
        assertEquals(BookingStatus.AWAITING_PRICE_CONFIRMATION, hotelStep.getStatus());
        assertEquals(BookingStatus.CONFIRMED, insuranceStep.getStatus());

        CompositeOrder completed = orchestrationService.confirmPriceAndResume(orderId);
        assertEquals(OrderStatus.COMPLETED, completed.getStatus());
        assertEquals(new BigDecimal("20400.00"), completed.getBasePrice());
        assertEquals(new BigDecimal("136.68"), completed.getServiceFee());
        assertEquals(new BigDecimal("20536.68"), completed.getTotalPrice());

        verifyExternalServers();
    }

    private void expectBookResponse(BookingStep step, UUID externalId, String statusValue, BigDecimal price) {
        ExternalServiceMock service = services.get(step.getType());
        String idField = externalId != null ? "\"id\": \"%s\",".formatted(externalId) : "";
        String priceField = price != null ? ",\"price\": %s".formatted(price.toPlainString()) : "";
        String body = """
                {
                  %s
                  "bookingReference": "%s",
                  "status": "%s",
                  "createdAt": "2026-12-01T10:00:00Z"
                  %s
                }
                """.formatted(idField, step.getId(), statusValue, priceField);

        service.server()
                .expect(requestTo(service.baseUrl() + "/api/v1/" + step.getType().name().toLowerCase() + "/book"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private void expectCancelSuccess(BookingStep step, UUID externalId) {
        ExternalServiceMock service = services.get(step.getType());
        String body = """
                {
                  "id": "%s",
                  "status": "CANCELLED",
                  "updatedAt": "2026-12-01T10:05:00Z"
                }
                """.formatted(externalId);

        service.server()
                .expect(requestTo(service.baseUrl() + "/api/v1/" + step.getType().name().toLowerCase() + "/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    private void verifyExternalServers() {
        services.values().forEach(mock -> mock.server().verify());
    }

    private CompositeOrderRepository createRepository() {
        return (CompositeOrderRepository) Proxy.newProxyInstance(
                CompositeOrderRepository.class.getClassLoader(),
                new Class<?>[]{CompositeOrderRepository.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("findById".equals(name)) {
                        UUID id = (UUID) args[0];
                        if (orderId.equals(id) && storedOrder != null) {
                            return Optional.of(storedOrder);
                        }
                        return Optional.empty();
                    }
                    if ("save".equals(name)) {
                        storedOrder = (CompositeOrder) args[0];
                        ReflectionTestUtils.setField(storedOrder, "id", orderId);
                        for (BookingStep step : storedOrder.getBookingSteps()) {
                            if (step.getId() == null) {
                                ReflectionTestUtils.setField(step, "id", UUID.randomUUID());
                            }
                        }
                        return storedOrder;
                    }
                    throw new UnsupportedOperationException("Unsupported method: " + name);
                });
    }

    private record ExternalServiceMock(String baseUrl, MockRestServiceServer server) {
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
