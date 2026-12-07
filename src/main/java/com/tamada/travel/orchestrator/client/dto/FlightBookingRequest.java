package com.tamada.travel.orchestrator.client.dto;

import java.util.UUID;

/** resourceId identifies the service class; seats are derived by the supplier from adults + children. */
public record FlightBookingRequest(UUID resourceId, UUID bookingReference, Integer adultsCount, Integer childrenCount, Integer infantsCount) {}
