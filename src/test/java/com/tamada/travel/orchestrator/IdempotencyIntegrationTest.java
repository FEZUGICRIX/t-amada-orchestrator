package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.observability.IdempotencyFilter;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class IdempotencyIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private CompositeOrderRepository orderRepository;

    @Test
    void shouldHandleIdempotentOrderCreationAndReplay() throws Exception {
        String idempotencyKey = "order-create-" + UUID.randomUUID();

        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new CreateBookingStepRequest(
                        BookingType.FLIGHT,
                        UUID.randomUUID(),
                        new BigDecimal("15000.00")
                ))
        );

        String requestJson = jsonMapper.writeValueAsString(request);

        // 1. First execution -> 201 Created
        MvcResult firstResult = mockMvc.perform(post("/api/v1/orders")
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andReturn();

        String firstResponseContent = firstResult.getResponse().getContentAsString();
        String createdOrderId = jsonMapper.readTree(firstResponseContent).get("id").asString();

        // 2. Second execution with identical payload and key -> 201 Replay
        mockMvc.perform(post("/api/v1/orders")
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isCreated())
                .andExpect(header().string(IdempotencyFilter.HEADER_IDEMPOTENT_REPLAYED, "true"))
                .andExpect(jsonPath("$.id").value(createdOrderId));

        // 3. Third execution with same key but DIFFERENT payload -> 422 Unprocessable Content
        CreateOrderRequest differentRequest = new CreateOrderRequest(
                List.of(new CreateBookingStepRequest(
                        BookingType.HOTEL,
                        UUID.randomUUID(),
                        new BigDecimal("50000.00")
                ))
        );

        mockMvc.perform(post("/api/v1/orders")
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(differentRequest)))
                .andExpect(status().is(422));

        // 4. Verify in DB: only one order was created with this ID
        assertEquals(1, orderRepository.findAll().stream()
                .filter(o -> o.getId().toString().equals(createdOrderId))
                .count());
    }

    @Test
    void shouldDistinguishQueryParamsAndHttpMethodForSameIdempotencyKey() throws Exception {
        // Create an order first
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new CreateBookingStepRequest(
                        BookingType.FLIGHT,
                        UUID.randomUUID(),
                        new BigDecimal("15000.00")
                ))
        );
        MvcResult createResult = mockMvc.perform(post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = jsonMapper.readTree(createResult.getResponse().getContentAsString()).get("id").asString();

        // 1. Call /start?async=true with Idempotency-Key -> 202 Accepted
        String asyncKey = "start-async-" + UUID.randomUUID();
        mockMvc.perform(post("/api/v1/orders/{id}/start?async=true", orderId)
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, asyncKey))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PROCESSING"));

        // 2. Replay exact same /start?async=true with same key -> 202 Replayed
        mockMvc.perform(post("/api/v1/orders/{id}/start?async=true", orderId)
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, asyncKey))
                .andExpect(status().isAccepted())
                .andExpect(header().string(IdempotencyFilter.HEADER_IDEMPOTENT_REPLAYED, "true"));

        // 3. Call /start (without ?async=true) with the SAME key -> 422 Unprocessable Content
        mockMvc.perform(post("/api/v1/orders/{id}/start", orderId)
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, asyncKey))
                .andExpect(status().is(422));

        // 4. Call /start?async=false with the SAME key -> 422 Unprocessable Content
        mockMvc.perform(post("/api/v1/orders/{id}/start?async=false", orderId)
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, asyncKey))
                .andExpect(status().is(422));

        // 5. Same URI & body with POST vs PUT (/hotel) and same Idempotency-Key -> 422 Unprocessable Content
        MvcResult secondOrderResult = mockMvc.perform(post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andReturn();
        String secondOrderId = jsonMapper.readTree(secondOrderResult.getResponse().getContentAsString()).get("id").asString();

        String hotelKey = "replace-hotel-" + UUID.randomUUID();
        String replaceBody = """
                {
                  "resourceId": "%s",
                  "price": 12000.00
                }
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/v1/orders/{id}/hotel", secondOrderId)
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, hotelKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replaceBody))
                .andExpect(status().isBadRequest());

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/orders/{id}/hotel", secondOrderId)
                        .header(IdempotencyFilter.HEADER_IDEMPOTENCY_KEY, hotelKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replaceBody))
                .andExpect(status().is(422));
    }
}
