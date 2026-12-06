package com.tamada.travel.orchestrator.client.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record TransferBookingRequest(UUID resourceId, UUID bookingReference, String destinationAddress,
                                     String outboundTime, String returnTime) {
    public TransferBookingRequest(UUID resourceId, UUID bookingReference) {
        this(resourceId, bookingReference, null, null, null);
    }
}
