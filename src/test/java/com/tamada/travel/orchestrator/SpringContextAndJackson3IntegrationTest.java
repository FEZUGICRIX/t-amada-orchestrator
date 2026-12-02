package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.client.dto.BookingResponse;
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
        OrderResponse created = compositeOrderService.createOrder(new CreateOrderRequest(
                List.of(
                        new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID(), new BigDecimal("10000.00")),
                        new CreateBookingStepRequest(
                                BookingType.HOTEL,
                                UUID.randomUUID(),
                                new BigDecimal("8000.00"),
                                1,
                                "2026-12-10",
                                "2026-12-15",
                                List.of(new HotelRoomRequest("Стандарт", "Базовый", new BigDecimal("8000.00")))
                        ),
                        new CreateBookingStepRequest(BookingType.TRANSFER, UUID.randomUUID(), new BigDecimal("2000.00"))
                ),
                List.of(new PassengerRequest(
                        PassengerType.ADULT, "Иван", "Иванов", LocalDate.of(1990, 5, 15), "Россия", "PASSPORT", "4500123456"
                )),
                null
        ));

        OrderResponse replaced = compositeOrderService.replaceHotel(created.id(), new ReplaceHotelRequest(
                UUID.randomUUID(),
                new BigDecimal("9000.00"),
                "2026-12-11",
                "2026-12-16",
                List.of(new HotelRoomRequest("Люкс", "Завтрак", new BigDecimal("9000.00")))
        ));
        assertEquals(BookingStatus.PENDING, replaced.bookingSteps().get(1).status());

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
}
