package com.tamada.travel.orchestrator.model;

import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

import static org.hibernate.annotations.UuidGenerator.Style.VERSION_7;

@Entity
@Table(name = "hotel_rooms")
@EntityListeners(AuditingEntityListener.class)
@NoArgsConstructor
@Getter
public class HotelRoom {

    @Id
    @UuidGenerator(style = VERSION_7)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "booking_step_id", nullable = false)
    private BookingStep bookingStep;

    @Column(name = "room_id")
    private UUID roomId;

    @Column(name = "variant_id", length = 255)
    private String variantId;

    @Column(nullable = false)
    private String category;

    @Column(nullable = false)
    private String tariff;

    @Column(name = "meal_type", length = 100)
    private String mealType;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal price = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(nullable = false)
    private Integer quantity = 1;

    @Column(name = "cancellation_policy", columnDefinition = "TEXT")
    private String cancellationPolicy;

    @Column(name = "stay_conditions", length = 1000)
    private String stayConditions;

    @CreatedDate
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(nullable = false)
    private Instant updatedAt;

    public HotelRoom(
            BookingStep bookingStep,
            String category,
            String tariff,
            BigDecimal price,
            String stayConditions
    ) {
        this(bookingStep, null, null, category, tariff, null, price, 1, null, stayConditions);
    }

    public HotelRoom(
            BookingStep bookingStep,
            String variantId,
            String category,
            String tariff,
            String mealType,
            BigDecimal price,
            String cancellationPolicy,
            String stayConditions
    ) {
        this(bookingStep, null, variantId, category, tariff, mealType, price, 1, cancellationPolicy, stayConditions);
    }

    public HotelRoom(
            BookingStep bookingStep,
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
        if (category == null || category.isBlank()) {
            throw new InvalidBookingDataException("Room category must not be empty");
        }
        if (tariff == null || tariff.isBlank()) {
            throw new InvalidBookingDataException("Room tariff must not be empty");
        }
        if (price != null && price.compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Room price must not be negative");
        }
        if (quantity != null && quantity < 1) {
            throw new InvalidBookingDataException("Room quantity must be positive");
        }

        this.bookingStep = bookingStep;
        this.roomId = roomId;
        this.variantId = normalizeOptional(variantId);
        this.category = category.trim();
        this.tariff = tariff.trim();
        this.mealType = normalizeOptional(mealType);
        this.price = price != null
                ? price.setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        this.quantity = quantity != null ? quantity : 1;
        this.cancellationPolicy = normalizeOptional(cancellationPolicy);
        this.stayConditions = stayConditions != null ? stayConditions.trim() : null;
    }

    private static String normalizeOptional(String value) {
        return value != null && !value.isBlank() ? value.trim() : null;
    }
}
