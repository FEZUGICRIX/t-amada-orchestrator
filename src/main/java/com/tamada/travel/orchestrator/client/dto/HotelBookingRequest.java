package com.tamada.travel.orchestrator.client.dto;

import java.util.UUID;

public record HotelBookingRequest(UUID resourceId, UUID bookingReference, int roomsCount, String checkIn, String checkOut) {}
