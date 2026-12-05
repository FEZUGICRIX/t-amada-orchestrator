package com.tamada.travel.orchestrator.client.dto;

import java.util.UUID;

public record FlightBookingRequest(UUID resourceId, UUID bookingReference, Integer adultsCount, Integer childrenCount, Integer infantsCount, String flightClass) {}
