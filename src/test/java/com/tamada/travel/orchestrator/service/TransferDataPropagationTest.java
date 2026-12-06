package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.service.mapper.OrderMapper;
import com.tamada.travel.orchestrator.service.validation.OrderValidator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;


class TransferDataPropagationTest {
    @Test
    void preservesTransferDetailsFromJsonThroughAssemblyAndResponse() {
        var json = JsonMapper.builder().build();
        var booking = json.readValue("""
                {"type":"TRANSFER","resourceId":"%s","destinationAddress":"Hotel street 1",
                 "outboundTime":"2026-12-10T12:00:00+05:00","returnTime":"2026-12-15T10:00:00+05:00",
                 "transferRouteType":"ROUND_TRIP"}
                """.formatted(UUID.randomUUID()), CreateBookingStepRequest.class);
        var order = new OrderRequestAssembler(new OrderValidator() {
            @Override
            public void validateBookings(List<CreateBookingStepRequest> bookings) { }
        })
                .assemble(new CreateOrderRequest(List.of(booking)));
        var response = new OrderMapper(json).toBookingStepResponse(order.getBookingSteps().getFirst());
        var result = json.readTree(json.writeValueAsString(response));
        assertEquals("Hotel street 1", result.path("destinationAddress").asString());
        assertEquals("2026-12-10T12:00:00+05:00", result.path("outboundTime").asString());
        assertEquals("2026-12-15T10:00:00+05:00", result.path("returnTime").asString());
        assertEquals("ROUND_TRIP", result.path("transferRouteType").asString());
    }

    @Test
    void supplierPayloadContainsTransferDetailsAndOmitsMissingReturnTime() {
        var json = JsonMapper.builder().build();
        var request = new com.tamada.travel.orchestrator.client.dto.TransferBookingRequest(
                UUID.randomUUID(), UUID.randomUUID(), "Hotel street 1", "2026-12-10T12:00:00+05:00", null);
        var result = json.readTree(json.writeValueAsString(request));
        assertEquals("Hotel street 1", result.path("destinationAddress").asString());
        assertEquals("2026-12-10T12:00:00+05:00", result.path("outboundTime").asString());
        org.junit.jupiter.api.Assertions.assertFalse(result.has("returnTime"));
        org.junit.jupiter.api.Assertions.assertFalse(result.has("transferRouteType"));
    }
}
