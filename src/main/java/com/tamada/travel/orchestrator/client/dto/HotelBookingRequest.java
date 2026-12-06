package com.tamada.travel.orchestrator.client.dto;

import java.util.UUID;
import java.util.List;

public record HotelBookingRequest(UUID resourceId, UUID bookingReference, List<Room> rooms, String checkIn, String checkOut) {
    public record Room(UUID roomId, int quantity) {}
}
