package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.client.dto.CancelBookingResponse;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Валидатор ответов внешних сервисов бронирования и отмены в рамках Saga Orchestration.
 */
@Component
public class StepResponseValidator {

    private static final String CONFIRMED_STATUS = "CONFIRMED";
    private static final String PRICE_CHANGED_STATUS = "PRICE_CHANGED";
    private static final String CANCELLED_STATUS = "CANCELLED";

    public void validateBookingResponse(UUID expectedReference, BookingResponse response) {
        if (response == null) {
            throw new IllegalStateException("External booking returned no response");
        }
        if (!expectedReference.equals(response.bookingReference())) {
            throw new IllegalStateException(
                    "Booking response reference does not match step " + expectedReference
            );
        }
        if (response.price() != null && response.price().compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalStateException("External booking price must not be negative");
        }
        if (CONFIRMED_STATUS.equalsIgnoreCase(response.status())) {
            if (response.id() == null) {
                throw new IllegalStateException("External booking id is missing");
            }
            return;
        }
        if (PRICE_CHANGED_STATUS.equalsIgnoreCase(response.status())) {
            if (response.price() == null) {
                throw new IllegalStateException("External booking price is missing for PRICE_CHANGED response");
            }
            return;
        }
        throw new IllegalStateException(
                "Unexpected external booking status: " + response.status()
        );
    }

    public void validateCancellationResponse(UUID expectedExternalId, CancelBookingResponse response) {
        if (response == null) {
            throw new IllegalStateException("External cancellation returned no response");
        }
        if (!expectedExternalId.equals(response.id())) {
            throw new IllegalStateException(
                    "Cancellation response id does not match external booking " + expectedExternalId
            );
        }
        if (!CANCELLED_STATUS.equalsIgnoreCase(response.status())) {
            throw new IllegalStateException(
                    "Unexpected external cancellation status: " + response.status()
            );
        }
    }
}
