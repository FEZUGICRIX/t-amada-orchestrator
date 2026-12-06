package com.tamada.travel.orchestrator.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.FlightDirection;
import com.tamada.travel.orchestrator.model.InsurancePlan;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.UUID;

@Schema(description = "Информация о шаге бронирования в составе заказа")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingStepResponse(
        @Schema(description = "Уникальный идентификатор шага бронирования (bookingReference)", example = "0199f000-0000-7000-8000-000000000002")
        UUID id,

        @Schema(description = "Тип бронирования", example = "FLIGHT")
        BookingType type,

        @Schema(description = "Идентификатор ресурса", example = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11")
        UUID resourceId,

        @Schema(description = "Статус шага бронирования (PENDING, PROCESSING, CONFIRMED, FAILED, CANCELLING, CANCELLED)", example = "CONFIRMED")
        BookingStatus status,

        @Schema(description = "Идентификатор созданной брони во внешнем сервисе (null до подтверждения)", example = "30000000-0000-4000-8000-000000000003")
        String externalId,

        @Schema(description = "Стоимость шага бронирования", example = "15000.00")
        BigDecimal price,

        @Schema(description = "Количество номеров (только для отеля)", example = "2")
        @JsonProperty("roomsCount")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Integer roomsCount,

        @Schema(description = "Дата заезда в отель (YYYY-MM-DD)", example = "2026-12-10")
        @JsonProperty("checkIn")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String checkIn,

        @Schema(description = "Дата выезда из отеля (YYYY-MM-DD)", example = "2026-12-15")
        @JsonProperty("checkOut")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String checkOut,

        @ArraySchema(schema = @Schema(description = "Список забронированных номеров в отеле"))
        @JsonProperty("rooms")
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<HotelRoomResponse> rooms,

        @Schema(description = "Код ошибки при сбое бронирования", example = "RESOURCE_UNAVAILABLE")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String errorCode,

        @Schema(description = "Техническое сообщение об ошибке от внешнего сервиса", example = "Resource is unavailable")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String errorMessage,

        @Schema(description = "Понятное пользователю сообщение об ошибке", example = "Выбранный номер в отеле недоступен для бронирования на указанные даты.")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String userMessage,

        @Schema(description = "Причина отмены шага (например, при компенсации Саги)", example = "Отменено: компенсация из-за сбоя бронирования отеля")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String cancellationReason,

        @Schema(description = "Подробная техническая информация об ошибке от поставщика")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        StepErrorDetailsResponse errorDetails,

        @Schema(description = "Дата вылета (только для FLIGHT)", example = "2026-12-10")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String departureDate,

        @Schema(description = "Дата прилёта (только для FLIGHT)", example = "2026-12-16")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String arrivalDate,

        @Schema(description = "Тариф страхования (BASIC или EXTENDED, только для INSURANCE)", example = "BASIC")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        InsurancePlan insurancePlan,

        @Schema(description = "Длительность поездки в днях (только для INSURANCE)", example = "6")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        Integer durationDays,

        @Schema(description = "Новая цена от поставщика, ожидающая согласия пользователя", example = "9500.00")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        BigDecimal proposedPrice,

        @Schema(description = "Предыдущая цена шага до согласования изменения цены", example = "8000.00")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        BigDecimal previousPrice,

        @Schema(description = "Направление рейса (только для FLIGHT)")
        FlightDirection flightDirection,
        String destinationAddress,
        String outboundTime,
        String returnTime,
        String transferRouteType
) {
    public BookingStepResponse(
            UUID id,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            String externalId,
            BigDecimal price,
            Integer roomsCount,
            String checkIn,
            String checkOut,
            List<HotelRoomResponse> rooms,
            String errorCode,
            String errorMessage,
            String userMessage,
            String cancellationReason,
            StepErrorDetailsResponse errorDetails,
            String departureDate,
            String arrivalDate,
            InsurancePlan insurancePlan,
            Integer durationDays,
            BigDecimal proposedPrice,
            BigDecimal previousPrice,
            FlightDirection flightDirection
    ) {
        this(id, type, resourceId, status, externalId, price, roomsCount, checkIn, checkOut, rooms, errorCode, errorMessage, userMessage, cancellationReason, errorDetails, departureDate, arrivalDate, insurancePlan, durationDays, proposedPrice, previousPrice, flightDirection, null, null, null, null);
    }

    public BookingStepResponse(
            UUID id,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            String externalId
    ) {
        this(id, type, resourceId, status, externalId, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP), null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public BookingStepResponse(
            UUID id,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            String externalId,
            BigDecimal price
    ) {
        this(id, type, resourceId, status, externalId, price, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public BookingStepResponse(
            UUID id,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            String externalId,
            BigDecimal price,
            Integer roomsCount,
            List<HotelRoomResponse> rooms
    ) {
        this(id, type, resourceId, status, externalId, price, roomsCount, null, null, rooms, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public BookingStepResponse(
            UUID id,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            String externalId,
            BigDecimal price,
            Integer roomsCount,
            List<HotelRoomResponse> rooms,
            String errorCode,
            String errorMessage,
            String userMessage,
            String cancellationReason,
            StepErrorDetailsResponse errorDetails
    ) {
        this(id, type, resourceId, status, externalId, price, roomsCount, null, null, rooms, errorCode, errorMessage, userMessage, cancellationReason, errorDetails, null, null, null, null, null, null, null);
    }

    public BookingStepResponse(
            UUID id,
            BookingType type,
            UUID resourceId,
            BookingStatus status,
            String externalId,
            BigDecimal price,
            Integer roomsCount,
            String checkIn,
            String checkOut,
            List<HotelRoomResponse> rooms,
            String errorCode,
            String errorMessage,
            String userMessage,
            String cancellationReason,
            StepErrorDetailsResponse errorDetails
    ) {
        this(id, type, resourceId, status, externalId, price, roomsCount, checkIn, checkOut, rooms, errorCode, errorMessage, userMessage, cancellationReason, errorDetails, null, null, null, null, null, null, null);
    }
}
