package com.tamada.travel.orchestrator.client.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record BookingResponse(
        UUID id,
        UUID bookingReference,
        String status,
        Instant createdAt,
        @JsonProperty("price")
        @JsonAlias({"actualPrice", "actual_price", "confirmedPrice", "confirmed_price", "totalPrice", "total_price", "newPrice", "new_price"})
        BigDecimal price,
        @JsonProperty("priceChanged")
        @JsonAlias({"price_changed"})
        Boolean priceChanged
) {
    public BookingResponse(
            UUID id,
            UUID bookingReference,
            String status,
            Instant createdAt
    ) {
        this(id, bookingReference, status, createdAt, null, null);
    }

    public BookingResponse(
            UUID id,
            UUID bookingReference,
            String status,
            Instant createdAt,
            BigDecimal price
    ) {
        this(id, bookingReference, status, createdAt, price, null);
    }
}
