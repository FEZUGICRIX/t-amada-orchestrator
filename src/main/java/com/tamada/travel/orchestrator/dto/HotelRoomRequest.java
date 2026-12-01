package com.tamada.travel.orchestrator.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.util.UUID;

@Schema(description = "Параметры выбранного варианта номера и тарифа в отеле")
public record HotelRoomRequest(
        @Schema(description = "Идентификатор типа номера в каталоге hotel-service (hotel_rooms.id)", example = "b1eebc99-9c0b-4ef8-bb6d-6bb9bd380a22")
        @JsonProperty("roomId")
        @JsonAlias({"room_id"})
        UUID roomId,

        @Schema(description = "Идентификатор выбранного варианта номера/тарифа в каталоге отеля", example = "b1eebc99-9c0b-4ef8-bb6d-6bb9bd380a22")
        @JsonProperty("variantId")
        @JsonAlias({"variant_id", "roomVariantId", "room_variant_id", "rateId", "rate_id", "optionId", "option_id"})
        String variantId,

        @Schema(description = "Категория или название номера в каталоге отеля (например: Стандарт двухместный, Люкс)", example = "Люкс")
        @JsonAlias({"roomName", "room_name", "name"})
        String category,

        @Schema(description = "Тариф проживания (например: Базовый, С завтраком, Все включено, Невозвратный)", example = "С завтраком")
        String tariff,

        @Schema(description = "Тип питания (например: RO, BB, HB, FB, AI, Без питания, Завтрак включён)", example = "BB")
        @JsonProperty("mealType")
        @JsonAlias({"meal_type", "boardType", "board_type", "mealPlan", "meal_plan"})
        String mealType,

        @Schema(description = "Стоимость проживания за единицу номера", example = "8500.00")
        @JsonAlias({"pricePerNight", "price_per_night"})
        @NotNull(message = "Room price must not be null")
        @PositiveOrZero(message = "Room price must not be negative")
        BigDecimal price,

        @Schema(description = "Количество номеров данного типа", example = "1", defaultValue = "1")
        @JsonProperty("quantity")
        @JsonAlias({"count", "rooms_count"})
        @Positive(message = "Room quantity must be positive")
        Integer quantity,

        @Schema(description = "Условия отмены бронирования (например: Бесплатная отмена до 24 часов до заезда, Невозвратный тариф)", example = "Бесплатная отмена до 14:00 дня заезда")
        @JsonProperty("cancellationPolicy")
        @JsonAlias({"cancellation_policy", "cancellationConditions", "cancellation_conditions", "cancelPolicy", "cancel_policy"})
        String cancellationPolicy,

        @Schema(description = "Условия проживания (например: Завтрак включен, бесплатная отмена до 24 часов, заезд с 14:00)", example = "Завтрак 'шведский стол' включен, заезд с 14:00")
        @JsonProperty("stayConditions")
        @JsonAlias({"stay_conditions", "conditions", "livingConditions", "living_conditions"})
        String stayConditions
) {
    public HotelRoomRequest {
        if (quantity == null) {
            quantity = 1;
        }
    }

    public HotelRoomRequest(String category, String tariff, BigDecimal price) {
        this(null, null, category, tariff, null, price, 1, null, null);
    }

    public HotelRoomRequest(String category, String tariff, BigDecimal price, String stayConditions) {
        this(null, null, category, tariff, null, price, 1, null, stayConditions);
    }

    public HotelRoomRequest(
            String variantId,
            String category,
            String tariff,
            String mealType,
            BigDecimal price,
            String cancellationPolicy,
            String stayConditions
    ) {
        this(null, variantId, category, tariff, mealType, price, 1, cancellationPolicy, stayConditions);
    }

    @AssertTrue(message = "Room category, roomId, or variantId must be provided")
    @JsonIgnore
    public boolean isRoomIdentifierPresent() {
        return roomId != null
                || (variantId != null && !variantId.isBlank())
                || (category != null && !category.isBlank());
    }

    public int effectiveQuantity() {
        return quantity != null ? quantity : 1;
    }

    public String effectiveCategory() {
        if (category != null && !category.isBlank()) {
            return category.trim();
        }
        if (variantId != null && !variantId.isBlank()) {
            return variantId.trim();
        }
        return roomId != null ? roomId.toString() : "Стандарт";
    }

    public String effectiveTariff() {
        if (tariff != null && !tariff.isBlank()) {
            return tariff.trim();
        }
        if (mealType != null && !mealType.isBlank()) {
            return mealType.trim();
        }
        return "Базовый";
    }
}
