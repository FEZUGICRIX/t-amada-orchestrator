package com.tamada.travel.orchestrator.service.orchestration;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Результат выполнения отдельного шага бронирования в Саге.
 */
public sealed interface StepExecutionResult {

    record Success(UUID externalBookingId) implements StepExecutionResult {
    }

    record PriceChanged(
            UUID externalBookingId,
            BigDecimal expectedPrice,
            BigDecimal actualPrice
    ) implements StepExecutionResult {
    }

    record Failure(RuntimeException exception) implements StepExecutionResult {
    }

    default boolean isSuccess() {
        return this instanceof Success;
    }

    default boolean isPriceChanged() {
        return this instanceof PriceChanged;
    }

    default boolean isFailure() {
        return this instanceof Failure;
    }
}
