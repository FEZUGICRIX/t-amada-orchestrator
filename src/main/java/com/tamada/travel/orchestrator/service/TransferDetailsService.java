package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.client.SupplierCatalogClient;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.model.*;
import org.springframework.stereotype.Service;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

@Service
public class TransferDetailsService {
    private final SupplierCatalogClient catalog;

    public TransferDetailsService(SupplierCatalogClient catalog) { this.catalog = catalog; }

    public void resolve(CompositeOrder order) {
        List<BookingStep> transfers = order.getBookingSteps().stream()
                .filter(step -> step.getType() == BookingType.TRANSFER && step.getStatus() == BookingStatus.PENDING).toList();
        if (transfers.isEmpty()) return;
        BookingStep hotel = requireHotel(order);
        String address = hotel.getDestinationAddress();
        if (address == null || address.isBlank()) {
            address = catalog.hotelAddress(hotel.getResourceId());
            hotel.retainHotelAddress(address);
        }
        for (BookingStep transfer : transfers) {
            String route = catalog.transferRouteType(transfer.getResourceId());
            validateTimes(transfer.getOutboundTime(), transfer.getReturnTime(), route);
            transfer.setTransferDetails(address, transfer.getOutboundTime(),
                    "ONE_WAY".equals(route) ? null : transfer.getReturnTime(), route);
        }
    }

    public static BookingStep requireHotel(CompositeOrder order) {
        return order.getBookingSteps().stream().filter(step -> step.getType() == BookingType.HOTEL && active(step))
                .findFirst().orElseThrow(() -> new InvalidBookingDataException("TRANSFER booking requires an active HOTEL booking"));
    }

    private static boolean active(BookingStep step) {
        return step.getStatus() != BookingStatus.CANCELLED && step.getStatus() != BookingStatus.CANCELLING
                && step.getStatus() != BookingStatus.FAILED;
    }

    public static void validateTimes(String outbound, String returning, String route) {
        if (!"ONE_WAY".equals(route) && !"ROUND_TRIP".equals(route))
            throw new InvalidBookingDataException("Valid transferRouteType is required");
        try {
            if (outbound == null) throw new InvalidBookingDataException("outboundTime is required");
            var departure = OffsetDateTime.parse(outbound).toInstant();
            if ("ROUND_TRIP".equals(route) && returning == null)
                throw new InvalidBookingDataException("returnTime is required for ROUND_TRIP");
            if (returning != null && !OffsetDateTime.parse(returning).toInstant().isAfter(departure))
                throw new InvalidBookingDataException("returnTime must be strictly after outboundTime");
        } catch (DateTimeParseException ex) {
            throw new InvalidBookingDataException("Transfer times must be ISO 8601 timestamps with timezone");
        }
    }
}
