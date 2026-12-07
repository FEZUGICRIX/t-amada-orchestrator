package com.tamada.travel.orchestrator.model;

import lombok.Getter;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/**
 * Тарифные планы страхования с фиксированной суточной ставкой на одного пассажира.
 */
public enum InsurancePlan {
    BASIC(new BigDecimal("75.00")),
    EXTENDED(new BigDecimal("90.00"));

    @Getter
    private final BigDecimal dailyRate;

    InsurancePlan(BigDecimal dailyRate) {
        this.dailyRate = dailyRate.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Рассчитывает ожидаемую стоимость страховки по суточной формуле:
     * {@code dailyRate * durationDays * passengersCount}.
     */
    public BigDecimal calculatePrice(int durationDays, int passengersCount) {
        return calculatePrice(durationDays, passengersCount, 0);
    }

    /** Group total: children pay 70%, infants are excluded, as in insurance search. */
    public BigDecimal calculatePrice(int durationDays, int adultsCount, int childrenCount) {
        if (durationDays < 1) {
            throw new InvalidBookingDataException("Insurance durationDays must be at least 1");
        }
        if (adultsCount < 0 || childrenCount < 0 || adultsCount + childrenCount < 1) {
            throw new InvalidBookingDataException("At least one passenger is required to calculate INSURANCE price");
        }
        return dailyRate
                .multiply(BigDecimal.valueOf(durationDays))
                .multiply(BigDecimal.valueOf(adultsCount).add(new BigDecimal("0.70").multiply(BigDecimal.valueOf(childrenCount))))
                .setScale(2, RoundingMode.HALF_UP);
    }

    public static InsurancePlan fromString(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        try {
            return InsurancePlan.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new InvalidBookingDataException(
                    "Unsupported insurance plan '" + value + "'. Supported plans: BASIC, EXTENDED"
            );
        }
    }
}
