package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.client.SupplierCatalogClient;
import com.tamada.travel.orchestrator.model.*;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TransferDetailsServiceTest {
    private final SupplierCatalogClient catalog = mock(SupplierCatalogClient.class);
    private final TransferDetailsService service = new TransferDetailsService(catalog);

    @Test void takesExactCatalogAddressAndRouteRatherThanClientValues() {
        CompositeOrder order = CompositeOrder.create();
        var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
        var transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        transfer.setTransferDetails("locationTag", "2026-12-12T23:50:00+03:00", "2026-12-13T01:00:00+03:00", "ONE_WAY");
        when(catalog.hotelAddress(hotel.getResourceId())).thenReturn("Сочи, ул. Морская, 12");
        when(catalog.transferRouteType(transfer.getResourceId())).thenReturn("ROUND_TRIP");
        service.resolve(order);
        assertEquals("Сочи, ул. Морская, 12", transfer.getDestinationAddress());
        assertEquals("ROUND_TRIP", transfer.getTransferRouteType());
    }

    @Test void comparesInstantsAcrossOffsets() {
        assertThrows(InvalidBookingDataException.class, () -> TransferDetailsService.validateTimes(
                "2026-12-12T23:50:00+03:00", "2026-12-13T00:30:00+05:00", "ROUND_TRIP"));
    }

    @Test void retainsAddressWhenConfirmedHotelIsNoLongerInAvailabilitySearch() {
        CompositeOrder order = CompositeOrder.create();
        var hotel = order.addBookingStep(BookingType.HOTEL, UUID.randomUUID(), BigDecimal.TEN);
        hotel.retainHotelAddress("Sold out hotel, exact street");
        hotel.startProcessing();
        hotel.confirm(UUID.randomUUID().toString());
        var transfer = order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        transfer.setTransferDetails("spoofed", "2026-12-12T23:50:00Z", null, "ONE_WAY");
        when(catalog.transferRouteType(transfer.getResourceId())).thenReturn("ONE_WAY");
        service.resolve(order);
        assertEquals("Sold out hotel, exact street", transfer.getDestinationAddress());
        verify(catalog, never()).hotelAddress(any());
    }

    @Test void requiresTimezoneAndReturnForRoundTrip() {
        assertThrows(InvalidBookingDataException.class, () -> TransferDetailsService.validateTimes(
                "2026-12-12T23:50:00", null, "ONE_WAY"));
        assertThrows(InvalidBookingDataException.class, () -> TransferDetailsService.validateTimes(
                "2026-12-12T23:50:00Z", null, "ROUND_TRIP"));
        assertDoesNotThrow(() -> TransferDetailsService.validateTimes("2026-12-12T23:50:00Z", null, "ONE_WAY"));
    }

    @Test void rejectsTransferWithoutHotel() {
        CompositeOrder order = CompositeOrder.create();
        order.addBookingStep(BookingType.TRANSFER, UUID.randomUUID(), BigDecimal.ONE);
        assertThrows(InvalidBookingDataException.class, () -> service.resolve(order));
        verifyNoInteractions(catalog);
    }
}
