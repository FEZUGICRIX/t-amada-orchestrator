package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.client.SupplierCatalogClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.mockito.Mockito.when;
import com.tamada.travel.orchestrator.config.SecurityProperties;
import com.tamada.travel.orchestrator.dto.BookingStepResponse;
import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.dto.HotelRoomRequest;
import com.tamada.travel.orchestrator.dto.OrderResponse;
import com.tamada.travel.orchestrator.dto.PassengerRequest;
import com.tamada.travel.orchestrator.dto.ReplaceHotelRequest;
import com.tamada.travel.orchestrator.dto.error.ErrorResponse;
import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.dto.outbox.OrderCreatedOutboxPayload;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.DocumentType;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import com.tamada.travel.orchestrator.service.CompositeOrderService;
import com.tamada.travel.orchestrator.service.error.StepErrorMapper;
import com.tamada.travel.orchestrator.service.orchestration.DistributedSagaLock;
import com.tamada.travel.orchestrator.service.orchestration.SagaLock;
import com.tamada.travel.orchestrator.service.security.EncryptionProperties;
import com.tamada.travel.orchestrator.service.sse.LocalOrderEventBroadcaster;
import com.tamada.travel.orchestrator.service.sse.OrderEventBroadcaster;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class SpringContextAndJackson3IntegrationTest {

    @MockitoBean
    private SupplierCatalogClient supplierCatalogClient;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private Clock clock;

    @Autowired
    private SagaLock sagaLock;

    @Autowired
    private OrderEventBroadcaster orderEventBroadcaster;

    @Autowired
    private SecurityProperties securityProperties;

    @Autowired
    private EncryptionProperties encryptionProperties;

    @Autowired
    private StepErrorMapper stepErrorMapper;

    @Autowired
    private CompositeOrderService compositeOrderService;

    @Autowired
    private CompositeOrderRepository compositeOrderRepository;

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @Test
    void shouldWireDiBeansWithoutAmbiguityOrJackson2ObjectMapperBean() {
        assertNotNull(jsonMapper);
        assertNotNull(clock);
        assertInstanceOf(DistributedSagaLock.class, sagaLock);
        assertEquals(1, applicationContext.getBeansOfType(SagaLock.class).size());
        assertInstanceOf(LocalOrderEventBroadcaster.class, orderEventBroadcaster);
        assertEquals(1, applicationContext.getBeansOfType(OrderEventBroadcaster.class).size());
        assertNotNull(securityProperties);
        assertNotNull(encryptionProperties);
        assertTrue(applicationContext.getBeansOfType(com.fasterxml.jackson.databind.ObjectMapper.class).isEmpty());
    }

    @Test
    void shouldSerializeAndDeserializeDtosDatesEnumsNullsAndUnknownFieldsWithJsonMapper() {
        UUID orderId = UUID.randomUUID();
        UUID stepId = UUID.randomUUID();
        UUID resourceId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-10-31T18:00:00Z");

        OrderResponse orderResponse = new OrderResponse(
                orderId,
                OrderStatus.NEW,
                createdAt,
                createdAt,
                List.of(new BookingStepResponse(stepId, BookingType.FLIGHT, resourceId, BookingStatus.PENDING, null))
        );

        String orderJson = jsonMapper.writeValueAsString(orderResponse);
        JsonNode orderTree = jsonMapper.readTree(orderJson);
        assertEquals("2026-10-31T18:00:00Z", orderTree.get("createdAt").asString());
        assertEquals("NEW", orderTree.get("status").asString());
        assertFalse(orderTree.has("failureReason"));
        assertFalse(orderTree.get("bookingSteps").get(0).has("externalId"));

        OrderResponse deserializedOrder = jsonMapper.readValue(orderJson, OrderResponse.class);
        assertEquals(orderId, deserializedOrder.id());
        assertEquals(OrderStatus.NEW, deserializedOrder.status());
        assertEquals(createdAt, deserializedOrder.createdAt());

        OrderCreatedOutboxPayload outboxPayload = new OrderCreatedOutboxPayload(
                orderId,
                OrderStatus.NEW,
                new BigDecimal("1000.00"),
                new BigDecimal("6.70"),
                new BigDecimal("1006.70"),
                new OrderCreatedOutboxPayload.CustomerContactPayload("+79990000000", "test@example.com"),
                new OrderCreatedOutboxPayload.GroupCompositionPayload(
                        1, 1, 0, 0,
                        List.of(new OrderCreatedOutboxPayload.PassengerPayload(
                                UUID.randomUUID(),
                                PassengerType.ADULT,
                                "Иван",
                                "Иванов",
                                LocalDate.of(1990, 5, 15),
                                "Россия",
                                DocumentType.RUSSIAN_PASSPORT,
                                "****5678"
                        ))
                ),
                List.of(),
                createdAt
        );
        String outboxJson = jsonMapper.writeValueAsString(outboxPayload);
        JsonNode outboxTree = jsonMapper.readTree(outboxJson);
        assertEquals("1990-05-15", outboxTree.get("groupComposition").get("passengers").get(0).get("birthDate").asString());
        assertEquals("2026-10-31T18:00:00Z", outboxTree.get("createdAt").asString());
        assertFalse(outboxTree.has("failureReason"));

        OrderCreatedOutboxPayload roundTripOutbox = jsonMapper.readValue(outboxJson, OrderCreatedOutboxPayload.class);
        assertEquals(LocalDate.of(1990, 5, 15), roundTripOutbox.groupComposition().passengers().get(0).birthDate());
        assertEquals(createdAt, roundTripOutbox.createdAt());

        String responseWithUnknown = """
                {
                  "id": "%s",
                  "bookingReference": "%s",
                  "status": "CONFIRMED",
                  "createdAt": "2026-10-31T18:00:00Z",
                  "unknownSupplierField": "ignored"
                }
                """.formatted(UUID.randomUUID(), stepId);
        BookingResponse bookingResponse = jsonMapper.readValue(responseWithUnknown, BookingResponse.class);
        assertEquals("CONFIRMED", bookingResponse.status());

        StepErrorDetailsResponse details = new StepErrorDetailsResponse(409, "Conflict", "Unavailable", "/book", "2026-10-31T18:00:00Z");
        String serializedDetails = stepErrorMapper.serialize(details);
        assertNotNull(serializedDetails);
        assertEquals(details, jsonMapper.readValue(serializedDetails, StepErrorDetailsResponse.class));

        String createOrderJson = """
                {
                  "bookings": [
                    {
                      "type": "FLIGHT",
                      "resourceId": "%s"
                    }
                  ],
                  "customer_contact": {
                    "phone": "+79991112233",
                    "email": "user@example.com"
                  }
                }
                """.formatted(resourceId);
        CreateOrderRequest createOrderRequest = jsonMapper.readValue(createOrderJson, CreateOrderRequest.class);
        assertNotNull(createOrderRequest.customerContact());
        assertEquals("+79991112233", createOrderRequest.customerContact().phone());

        ErrorResponse errorResponse = new ErrorResponse(createdAt, 404, "Not Found", "Missing", "/api/v1/orders/1", null);
        String errorJson = jsonMapper.writeValueAsString(errorResponse);
        assertEquals("2026-10-31T18:00:00Z", jsonMapper.readTree(errorJson).get("timestamp").asString());
    }

    @Test
    void shouldExecuteReplaceHotelAndCancelPendingAndFailedStepsAcrossRealJpaBoundaries() {
        UUID hotelId = UUID.randomUUID();
        UUID replacementHotelId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        when(supplierCatalogClient.hotelAddress(hotelId)).thenReturn("Initial hotel address");
        when(supplierCatalogClient.hotelAddress(replacementHotelId)).thenReturn("Replacement hotel address");
        when(supplierCatalogClient.transferRouteType(transferId)).thenReturn("ROUND_TRIP");
        OrderResponse created = compositeOrderService.createOrder(new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")),
                        new CreateBookingStepRequest(
                                BookingType.HOTEL,
                                hotelId,
                                new BigDecimal("8000.00"),
                                1,
                                "2026-12-10",
                                "2026-12-15",
                                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Стандарт", "Базовый", null, new BigDecimal("8000.00"), 1, null, null))
                        ),
                        new CreateBookingStepRequest(BookingType.TRANSFER, transferId, new BigDecimal("2000.00"),
                                null, null, null, null, null, null, null, null, null,
                                "Untrusted client address", "2026-12-10T12:00:00+05:00",
                                "2026-12-15T10:00:00+05:00", "ONE_WAY")
                ),
                List.of(new PassengerRequest(
                        PassengerType.ADULT, "Иван", "Иванов", LocalDate.of(1990, 5, 15), "Россия", "PASSPORT", "4500123456"
                )),
                null
        ));

        assertEquals("Initial hotel address", created.bookingSteps().get(2).destinationAddress());
        assertEquals("ROUND_TRIP", created.bookingSteps().get(2).transferRouteType());
        var persistedTransfer = compositeOrderRepository.findById(created.id()).orElseThrow()
                .findBookingStep(created.bookingSteps().get(2).id()).orElseThrow();
        assertEquals("Initial hotel address", persistedTransfer.getDestinationAddress());
        assertEquals("2026-12-10T12:00:00+05:00", persistedTransfer.getOutboundTime());
        assertEquals("2026-12-15T10:00:00+05:00", persistedTransfer.getReturnTime());
        assertEquals("ROUND_TRIP", persistedTransfer.getTransferRouteType());

        OrderResponse replaced = compositeOrderService.replaceHotel(created.id(), new ReplaceHotelRequest(
                replacementHotelId,
                new BigDecimal("9000.00"),
                "2026-12-11",
                "2026-12-16",
                List.of(new HotelRoomRequest(UUID.randomUUID(), null, "Люкс", "Завтрак", null, new BigDecimal("9000.00"), 1, null, null))
        ));
        assertEquals(BookingStatus.PENDING, replaced.bookingSteps().get(1).status());
        assertEquals("Replacement hotel address", replaced.bookingSteps().get(2).destinationAddress());
        var persistedReplacementTransfer = compositeOrderRepository.findById(created.id()).orElseThrow()
                .findBookingStep(created.bookingSteps().get(2).id()).orElseThrow();
        assertEquals("Replacement hotel address", persistedReplacementTransfer.getDestinationAddress());

        UUID transferStepId = replaced.bookingSteps().get(2).id();
        OrderResponse afterPendingCancel = compositeOrderService.cancelStep(created.id(), transferStepId);
        assertEquals(BookingStatus.CANCELLED, afterPendingCancel.bookingSteps().get(2).status());

        // Переводим шаг отеля в FAILED в БД и отменяем его через cancelStep
        UUID hotelStepId = replaced.bookingSteps().get(1).id();
        CompositeOrder stored = compositeOrderRepository.findById(created.id()).orElseThrow();
        stored.startProcessing();
        stored.findBookingStep(hotelStepId).orElseThrow().startProcessing();
        stored.failBookingStep(hotelStepId, "RESOURCE_UNAVAILABLE", "No rooms", "Нет мест", null);
        compositeOrderRepository.save(stored);

        OrderResponse afterFailedCancel = compositeOrderService.cancelStep(created.id(), hotelStepId);
        assertEquals(BookingStatus.CANCELLED, afterFailedCancel.bookingSteps().get(1).status());
        assertEquals(new BigDecimal("10000.00"), afterFailedCancel.basePrice());
    }

    @Test
    void shouldPersistSelectedMealVariantsAndBookTheirRoomIdsThroughRealHttpClient() {
        UUID hotelId = UUID.randomUUID();
        UUID roomOnlyVariant = UUID.randomUUID();
        UUID breakfastVariant = UUID.randomUUID();
        var created = compositeOrderService.createOrder(new CreateOrderRequest(List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")),
                new CreateBookingStepRequest(BookingType.HOTEL, hotelId, new BigDecimal("4000.00"),
                        3, "2026-12-12", "2026-12-15", List.of(
                        new HotelRoomRequest(null, roomOnlyVariant.toString(), "Standard", "Flexible", "RO",
                                new BigDecimal("1000.00"), 2, null, null),
                        new HotelRoomRequest(null, breakfastVariant.toString(), "Standard", "Breakfast", "BB",
                                new BigDecimal("2000.00"), 1, null, null))))));
        var hotelResponse = created.bookingSteps().get(1);
        assertEquals(3, hotelResponse.roomsCount());
        assertEquals(List.of("RO", "BB"), hotelResponse.rooms().stream().map(r -> r.mealType()).toList());

        transactionTemplate.executeWithoutResult(status -> {
            var stored = compositeOrderRepository.findById(created.id()).orElseThrow();
            var hotel = stored.findBookingStep(hotelResponse.id()).orElseThrow();
            assertEquals(3, hotel.getRoomsCount());
            assertEquals("2026-12-12", hotel.getCheckIn());
            assertEquals("2026-12-15", hotel.getCheckOut());
            assertEquals(List.of(roomOnlyVariant.toString(), breakfastVariant.toString()),
                    hotel.getRooms().stream().map(r -> r.getVariantId()).toList());
            assertEquals(List.of("RO", "BB"), hotel.getRooms().stream().map(r -> r.getMealType()).toList());
            assertEquals(List.of(2, 1), hotel.getRooms().stream().map(r -> r.getQuantity()).toList());
            stored.startProcessing();
            hotel.startProcessing();
        });

        var builder = org.springframework.web.client.RestClient.builder();
        var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
        var client = new com.tamada.travel.orchestrator.client.RestBookingClient(BookingType.HOTEL,
                builder, java.net.URI.create("http://hotel.test"), "/api/v1/hotel/book", "/api/v1/hotel/cancel");
        UUID externalId = UUID.randomUUID();
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("http://hotel.test/api/v1/hotel/book"))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.method(org.springframework.http.HttpMethod.POST))
                .andExpect(request -> {
                    var body = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString();
                    assertEquals(jsonMapper.readTree("""
                            {"resourceId":"%s","bookingReference":"%s","checkIn":"2026-12-12",
                             "checkOut":"2026-12-15","rooms":[{"roomId":"%s","quantity":2},{"roomId":"%s","quantity":1}]}
                            """.formatted(hotelId, hotelResponse.id(), roomOnlyVariant, breakfastVariant)),
                            jsonMapper.readTree(body));
                })
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess("""
                        {"id":"%s","bookingReference":"%s","status":"CONFIRMED","price":4000.00}
                        """.formatted(externalId, hotelResponse.id()), org.springframework.http.MediaType.APPLICATION_JSON));
        var executor = new com.tamada.travel.orchestrator.service.orchestration.StepExecutor(
                new com.tamada.travel.orchestrator.client.BookingClientRegistry(List.of(client)),
                new com.tamada.travel.orchestrator.service.orchestration.StepResponseValidator(),
                compositeOrderRepository, transactionTemplate);
        var result = executor.executeStep(created.id(), hotelResponse.id(), BookingType.HOTEL, hotelId, (order, step) -> { });
        assertInstanceOf(com.tamada.travel.orchestrator.service.orchestration.StepExecutionResult.Success.class, result);
        server.verify();
        var confirmedHotel = compositeOrderRepository.findById(created.id()).orElseThrow()
                .findBookingStep(hotelResponse.id()).orElseThrow();
        assertEquals(BookingStatus.CONFIRMED, confirmedHotel.getStatus());
        assertEquals(externalId.toString(), confirmedHotel.getExternalId());
    }
}
