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
                if (request.rooms() == null || request.rooms().isEmpty() || request.checkIn() == null || request.checkOut() == null
                        || !LocalDate.parse(request.checkOut()).isAfter(LocalDate.parse(request.checkIn()))) {
                    throw new IllegalArgumentException("HOTEL requires rooms and valid stay dates");
                }
                var rooms = request.rooms().stream().map(room -> {
                    if (room == null || (room.quantity() != null && room.quantity() < 1)) {
                        throw new IllegalArgumentException("HOTEL room and positive quantity are required");
                    }
                    return new HotelBookingRequest.Room(
                            com.tamada.travel.orchestrator.dto.HotelRoomRequest.resolvedRoomId(room.roomId(), room.variantId()),
                            room.quantity() == null ? 1 : room.quantity());
                }).toList();
                yield new HotelBookingRequest(request.resourceId(), request.bookingReference(), rooms,
                        request.checkIn(), request.checkOut());
            }
            case INSURANCE -> new InsuranceBookingRequest(request.resourceId(), request.bookingReference());
            case TRANSFER -> {
                if (request.destinationAddress() == null || request.destinationAddress().isBlank()
                        || request.destinationAddress().length() > 255) {
                    throw new IllegalArgumentException("TRANSFER requires the selected hotel address");
                }
                com.tamada.travel.orchestrator.service.TransferDetailsService.validateTimes(
                        request.outboundTime(), request.returnTime(), request.transferRouteType());
                yield new TransferBookingRequest(request.resourceId(), request.bookingReference(),
                        request.destinationAddress(), request.outboundTime(), request.returnTime());
            }
        };
    }
}
