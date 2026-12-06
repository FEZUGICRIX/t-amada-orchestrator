package com.tamada.travel.orchestrator.client.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Internal booking context retained for client compatibility.
 * REST calls serialize service-specific DTOs via SupplierBookingRequests.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingRequest(
        UUID resourceId,
        UUID bookingReference,
        BigDecimal price,
        String currency,
        Integer seatsCount,
        Integer adultsCount,
        Integer childrenCount,
        Integer infantsCount,
        String checkIn,
        String checkOut,
        String departureDate,
        String arrivalDate,
        String insurancePlan,
        Integer durationDays,
        List<RoomDetail> rooms,
        CustomerContactDetail customerContact,
        String destinationAddress,
        String outboundTime,
        String returnTime,
        String transferRouteType
) {
    public BookingRequest(
            UUID resourceId,
            UUID bookingReference,
            BigDecimal price,
            String currency,
            Integer seatsCount,
            Integer adultsCount,
            Integer childrenCount,
            Integer infantsCount,
            String checkIn,
            String checkOut,
            String departureDate,
            String arrivalDate,
            String insurancePlan,
            Integer durationDays,
            List<RoomDetail> rooms,
            CustomerContactDetail customerContact
    ) {
        this(resourceId, bookingReference, price, currency, seatsCount, adultsCount, childrenCount, infantsCount, checkIn, checkOut, departureDate, arrivalDate, insurancePlan, durationDays, rooms, customerContact, null, null, null, null);
    }

    public BookingRequest(UUID resourceId, UUID bookingReference) {
        this(resourceId, bookingReference, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public BookingRequest(
            UUID resourceId,
            UUID bookingReference,
            BigDecimal price,
            String currency,
            Integer seatsCount,
            Integer adultsCount,
            Integer childrenCount,
            Integer infantsCount,
            String checkIn,
            String checkOut,
            List<RoomDetail> rooms,
            CustomerContactDetail customerContact
    ) {
        this(resourceId, bookingReference, price, currency, seatsCount, adultsCount, childrenCount, infantsCount, checkIn, checkOut, null, null, null, null, rooms, customerContact);
    }

    public BookingRequest(
            UUID resourceId,
            UUID bookingReference,
            BigDecimal price,
            String currency,
            Integer seatsCount,
            Integer adultsCount,
            Integer childrenCount,
            Integer infantsCount,
            List<RoomDetail> rooms,
            CustomerContactDetail customerContact
    ) {
        this(resourceId, bookingReference, price, currency, seatsCount, adultsCount, childrenCount, infantsCount, null, null, null, null, null, null, rooms, customerContact);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RoomDetail(
            UUID id,
            UUID roomId,
            String variantId,
            String category,
            String tariff,
            String mealType,
            BigDecimal price,
            Integer quantity,
            String cancellationPolicy,
            String stayConditions
    ) {
        public RoomDetail(
                UUID id,
                String category,
                String tariff,
                BigDecimal price,
                String stayConditions
        ) {
            this(id, null, null, category, tariff, null, price, 1, null, stayConditions);
        }

        public RoomDetail(
                UUID id,
                String variantId,
                String category,
                String tariff,
                String mealType,
                BigDecimal price,
                String cancellationPolicy,
                String stayConditions
        ) {
            this(id, null, variantId, category, tariff, mealType, price, 1, cancellationPolicy, stayConditions);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CustomerContactDetail(
            String phone,
            String email
    ) {
    }
}
