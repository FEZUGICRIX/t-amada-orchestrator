package com.tamada.travel.orchestrator.client.dto;

import com.tamada.travel.orchestrator.model.BookingType;
import java.time.LocalDate;
import java.util.Objects;

/** Maps the internal booking context to the exact supplier wire contract. */
public final class SupplierBookingRequests {
    private SupplierBookingRequests() {}

    public static Object from(BookingType type, BookingRequest request) {
        Objects.requireNonNull(request, "Booking request is required");
        Objects.requireNonNull(request.resourceId(), "resourceId is required");
        Objects.requireNonNull(request.bookingReference(), "bookingReference is required");
        return switch (type) {
            case FLIGHT -> {
                if (request.adultsCount() == null || request.adultsCount() < 1
                        || request.childrenCount() == null || request.childrenCount() < 0
                        || request.infantsCount() == null || request.infantsCount() < 0) {
                    throw new IllegalArgumentException("Valid passenger counts are required for FLIGHT");
                }
                yield new FlightBookingRequest(request.resourceId(), request.bookingReference(),
                        request.adultsCount(), request.childrenCount(), request.infantsCount(), "ECONOMY");
            }
            case HOTEL -> {
                int count = request.rooms() == null ? 0 : request.rooms().stream()
                        .mapToInt(room -> room.quantity() == null ? 1 : room.quantity()).sum();
                if (count < 1 || request.checkIn() == null || request.checkOut() == null
                        || !LocalDate.parse(request.checkOut()).isAfter(LocalDate.parse(request.checkIn()))) {
                    throw new IllegalArgumentException("HOTEL requires rooms and valid stay dates");
                }
                yield new HotelBookingRequest(request.resourceId(), request.bookingReference(), count,
                        request.checkIn(), request.checkOut());
            }
            case INSURANCE -> new InsuranceBookingRequest(request.resourceId(), request.bookingReference());
            case TRANSFER -> new TransferBookingRequest(request.resourceId(), request.bookingReference());
        };
    }
}
