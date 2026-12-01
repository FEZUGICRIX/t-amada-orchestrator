package com.tamada.travel.orchestrator.dto.outbox;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.InsurancePlan;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.model.PassengerType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record OrderCreatedOutboxPayload(
        UUID orderId,
        OrderStatus status,
        BigDecimal basePrice,
        BigDecimal serviceFee,
        BigDecimal totalPrice,
        CustomerContactPayload customerContact,
        GroupCompositionPayload groupComposition,
        List<SelectedOptionPayload> selectedOptions,
        Instant createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String failureReason,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String userMessage
) {
    public OrderCreatedOutboxPayload(
            UUID orderId,
            OrderStatus status,
            BigDecimal basePrice,
            BigDecimal serviceFee,
            BigDecimal totalPrice,
            CustomerContactPayload customerContact,
            GroupCompositionPayload groupComposition,
            List<SelectedOptionPayload> selectedOptions,
            Instant createdAt
    ) {
        this(
                orderId,
                status,
                basePrice,
                serviceFee,
                totalPrice,
                customerContact,
                groupComposition,
                selectedOptions,
                createdAt,
                null,
                null
        );
    }
    public OrderCreatedOutboxPayload(
            UUID orderId,
            OrderStatus status,
            CustomerContactPayload customerContact,
            GroupCompositionPayload groupComposition,
            List<SelectedOptionPayload> selectedOptions,
            Instant createdAt
    ) {
        this(
                orderId,
                status,
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                customerContact,
                groupComposition,
                selectedOptions,
                createdAt
        );
    }

    public record CustomerContactPayload(
            String phone,
            String email
    ) {
    }

    public record GroupCompositionPayload(
            int totalPassengers,
            int adultsCount,
            int childrenCount,
            int infantsCount,
            List<PassengerPayload> passengers
    ) {
    }

    public record PassengerPayload(
            UUID id,
            PassengerType type,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String citizenship,
            String documentType,
            String documentNumber,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String maskedDocumentNumber
    ) {
        public PassengerPayload(
                UUID id,
                PassengerType type,
                String firstName,
                String lastName,
                LocalDate birthDate,
                String citizenship,
                String documentType,
                String documentNumber
        ) {
            this(id, type, firstName, lastName, birthDate, citizenship, documentType, documentNumber, maskDocument(documentNumber));
        }

        public static String maskDocument(String doc) {
            if (doc == null || doc.isBlank()) {
                return doc;
            }
            int len = doc.length();
            if (len <= 4) {
                return "****";
            }
            return "*".repeat(len - 4) + doc.substring(len - 4);
        }
    }

    public record SelectedOptionPayload(
            UUID stepId,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            BigDecimal price,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            Integer roomsCount,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String checkIn,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String checkOut,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            List<HotelRoomPayload> rooms,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String departureDate,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String arrivalDate,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            InsurancePlan insurancePlan,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            Integer durationDays,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            BigDecimal proposedPrice
    ) {
        public SelectedOptionPayload(
                UUID stepId,
                BookingType type,
                UUID resourceId,
                BookingStatus status,
                BigDecimal price,
                Integer roomsCount,
                String checkIn,
                String checkOut,
                List<HotelRoomPayload> rooms
        ) {
            this(stepId, type, resourceId, status, price, roomsCount, checkIn, checkOut, rooms, null, null, null, null, null);
        }

        public SelectedOptionPayload(
                UUID stepId,
                BookingType type,
                UUID resourceId,
                BookingStatus status,
                BigDecimal price,
                Integer roomsCount,
                List<HotelRoomPayload> rooms
        ) {
            this(stepId, type, resourceId, status, price, roomsCount, null, null, rooms, null, null, null, null, null);
        }

        public SelectedOptionPayload(
                UUID stepId,
                BookingType type,
                UUID resourceId,
                BookingStatus status,
                BigDecimal price
        ) {
            this(stepId, type, resourceId, status, price, null, null, null, null, null, null, null, null, null);
        }

        public SelectedOptionPayload(
                UUID stepId,
                BookingType type,
                UUID resourceId,
                BookingStatus status
        ) {
            this(stepId, type, resourceId, status, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP), null, null, null, null, null, null, null, null, null);
        }
    }

    public record HotelRoomPayload(
            UUID id,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            UUID roomId,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String variantId,
            String category,
            String tariff,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String mealType,
            BigDecimal price,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            Integer quantity,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String cancellationPolicy,
            String stayConditions
    ) {
        public HotelRoomPayload(
                UUID id,
                String category,
                String tariff,
                BigDecimal price,
                String stayConditions
        ) {
            this(id, null, null, category, tariff, null, price, 1, null, stayConditions);
        }

        public HotelRoomPayload(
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
}
