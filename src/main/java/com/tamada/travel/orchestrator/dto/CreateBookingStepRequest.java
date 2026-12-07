package com.tamada.travel.orchestrator.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.FlightDirection;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Schema(description = "Запрос на добавление шага бронирования")
public record CreateBookingStepRequest(
        @Schema(description = "Тип бронирования (FLIGHT, HOTEL, INSURANCE, TRANSFER)", example = "FLIGHT")
        @NotNull(message = "Booking type must not be null")
        BookingType type,

        @Schema(description = "Идентификатор бронируемого ресурса во внешнем сервисе (UUID v4 из каталога сервиса)", example = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11")
        @NotNull(message = "Resource id must not be null")
        UUID resourceId,

        @Schema(description = "Стоимость услуги за всю группу; для INSURANCE — totalPrice поиска, без повторного умножения на пассажиров", example = "15000.00")
        @PositiveOrZero(message = "Price must not be negative")
        BigDecimal price,

        @Schema(description = "Количество номеров в отеле", example = "2")
        @JsonProperty("roomsCount")
        @JsonAlias({"rooms_count", "roomCount", "room_count"})
        @Positive(message = "Rooms count must be positive")
        Integer roomsCount,

        @Schema(description = "Дата заезда в отель в формате YYYY-MM-DD (обязательна для HOTEL)", example = "2026-12-10")
        @JsonProperty("checkIn")
        @JsonAlias({"check_in"})
        @Pattern(regexp = "^\\d{4}-\\d{2}-\\d{2}$", message = "checkIn must be in YYYY-MM-DD format")
        String checkIn,

        @Schema(description = "Дата выезда из отеля в формате YYYY-MM-DD (обязательна для HOTEL)", example = "2026-12-15")
        @JsonProperty("checkOut")
        @JsonAlias({"check_out"})
        @Pattern(regexp = "^\\d{4}-\\d{2}-\\d{2}$", message = "checkOut must be in YYYY-MM-DD format")
        String checkOut,

        @ArraySchema(schema = @Schema(description = "Параметры каждого выбранного номера (только для отеля)"))
        @Size(max = 10, message = "Rooms must contain no more than 10 items")
        @JsonProperty("rooms")
        List<@NotNull(message = "Room must not be null") @Valid HotelRoomRequest> rooms,

        @Schema(description = "Дата вылета (YYYY-MM-DD или ISO-8601, только для FLIGHT)", example = "2026-12-10")
        @JsonProperty("departureDate")
        @JsonAlias({"departure_date", "departureAt", "departure_at"})
        String departureDate,

        @Schema(description = "Дата прилёта (YYYY-MM-DD или ISO-8601, только для FLIGHT)", example = "2026-12-16")
        @JsonProperty("arrivalDate")
        @JsonAlias({"arrival_date", "arrivalAt", "arrival_at"})
        String arrivalDate,

        @Schema(description = "Тарифный план страхования (BASIC или EXTENDED, только для INSURANCE)", example = "BASIC")
        @JsonProperty("insurancePlan")
        @JsonAlias({"insurance_plan", "plan", "coverageType", "coverage_type", "tariff"})
        String insurancePlan,

        @Schema(description = "Длительность страхования в днях, включая обе крайние даты перелётов/проживания", example = "6")
        @JsonProperty("durationDays")
        @JsonAlias({"duration_days", "days"})
        @Positive(message = "Duration days must be positive")
        Integer durationDays,

        @Schema(description = "Направление рейса (только для FLIGHT); по умолчанию OUTBOUND", example = "OUTBOUND")
        FlightDirection flightDirection,
        @Schema(description = "Точный адрес отеля; определяется оркестратором по каталогу")
        String destinationAddress,
        @Schema(description = "Время подачи трансфера, ISO 8601 с часовым поясом", example = "2026-12-12T23:50:00+03:00")
        String outboundTime,
        @Schema(description = "Время обратного трансфера; обязательно для ROUND_TRIP")
        String returnTime,
        @Schema(description = "Тип поездки из каталога выбранного транспорта", allowableValues = {"ONE_WAY", "ROUND_TRIP"})
        String transferRouteType
) {
    public CreateBookingStepRequest(
            BookingType type,
            UUID resourceId,
            BigDecimal price,
            Integer roomsCount,
            String checkIn,
            String checkOut,
            List<HotelRoomRequest> rooms,
            String departureDate,
            String arrivalDate,
            String insurancePlan,
            Integer durationDays,
            FlightDirection flightDirection
    ) {
        this(type, resourceId, price, roomsCount, checkIn, checkOut, rooms, departureDate, arrivalDate, insurancePlan, durationDays, flightDirection, null, null, null, null);
    }

    public CreateBookingStepRequest {
        if (type == BookingType.FLIGHT && flightDirection == null) {
            flightDirection = FlightDirection.OUTBOUND;
        }
    }

    public CreateBookingStepRequest(
            BookingType type, UUID resourceId, BigDecimal price, Integer roomsCount,
            String checkIn, String checkOut, List<HotelRoomRequest> rooms,
            String departureDate, String arrivalDate, String insurancePlan, Integer durationDays
    ) {
        this(type, resourceId, price, roomsCount, checkIn, checkOut, rooms,
                departureDate, arrivalDate, insurancePlan, durationDays, null);
    }

    public CreateBookingStepRequest(BookingType type, UUID resourceId, FlightDirection flightDirection) {
        this(type, resourceId, BigDecimal.ZERO, null, null, null, null, null, null, null, null, flightDirection);
    }

    public CreateBookingStepRequest(BookingType type, UUID resourceId) {
        this(type, resourceId, BigDecimal.ZERO, null, null, null, null, null, null, null, null);
    }

    public CreateBookingStepRequest(BookingType type, UUID resourceId, BigDecimal price) {
        this(type, resourceId, price, null, null, null, null, null, null, null, null);
    }

    public CreateBookingStepRequest(
            BookingType type,
            UUID resourceId,
            BigDecimal price,
            List<HotelRoomRequest> rooms
    ) {
        this(type, resourceId, price, totalQuantity(rooms), null, null, rooms, null, null, null, null);
    }

    public CreateBookingStepRequest(
            BookingType type,
            UUID resourceId,
            BigDecimal price,
            Integer roomsCount,
            List<HotelRoomRequest> rooms
    ) {
        this(type, resourceId, price, roomsCount, null, null, rooms, null, null, null, null);
    }

    public CreateBookingStepRequest(
            BookingType type,
            UUID resourceId,
            BigDecimal price,
            Integer roomsCount,
            String checkIn,
            String checkOut,
            List<HotelRoomRequest> rooms
    ) {
        this(type, resourceId, price, roomsCount, checkIn, checkOut, rooms, null, null, null, null);
    }

    private static Integer totalQuantity(List<HotelRoomRequest> rooms) {
        if (rooms == null || rooms.isEmpty()) {
            return null;
        }
        return rooms.stream().mapToInt(HotelRoomRequest::effectiveQuantity).sum();
    }
}
