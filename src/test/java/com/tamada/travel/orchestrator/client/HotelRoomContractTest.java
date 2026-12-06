package com.tamada.travel.orchestrator.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.client.dto.SupplierBookingRequests;
import com.tamada.travel.orchestrator.dto.HotelRoomRequest;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.service.validation.OrderValidator;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class HotelRoomContractTest {
    @Test
    void sendsSelectedCatalogRoomsAndQuantitiesWithoutDisplayOrAggregateFields() throws Exception {
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        var request = new BookingRequest(UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, "RUB",
                null, null, null, null, "2026-12-12", "2026-12-15", List.of(
                new BookingRequest.RoomDetail(UUID.randomUUID(), first, null, "Standard", "Flex", "RO", BigDecimal.ONE, 2, null, null),
                new BookingRequest.RoomDetail(UUID.randomUUID(), null, second.toString(), "Standard", "Breakfast", "BB", BigDecimal.TEN, 1, null, null)), null);
        var json = new ObjectMapper().valueToTree(SupplierBookingRequests.from(BookingType.HOTEL, request));
        var expected = new ObjectMapper().readTree("""
                {"resourceId":"%s","bookingReference":"%s","checkIn":"2026-12-12","checkOut":"2026-12-15",
                 "rooms":[{"roomId":"%s","quantity":2},{"roomId":"%s","quantity":1}]}
                """.formatted(request.resourceId(), request.bookingReference(), first, second));
        assertEquals(expected, json);
    }

    @Test
    void rejectsCategoryOnlyMalformedAndConflictingIdentifiers() {
        UUID roomId = UUID.randomUUID();
        for (var room : List.of(
                new HotelRoomRequest("Standard", "Flex", BigDecimal.ONE),
                new HotelRoomRequest(null, "invalid", "Standard", null, null, BigDecimal.ONE, 1, null, null),
                new HotelRoomRequest(roomId, UUID.randomUUID().toString(), "Standard", null, null, BigDecimal.ONE, 1, null, null))) {
            assertFalse(room.isRoomIdentifierPresent());
            assertThrows(InvalidBookingDataException.class, () -> new OrderValidator().validateHotelReplacement(
                    UUID.randomUUID(), BigDecimal.ONE, 1, "2026-12-12", "2026-12-15", List.of(room)));
        }
    }

    @Test
    void acceptsMatchingIdentifiersAndDefaultQuantity() {
        UUID id = UUID.randomUUID();
        var room = new HotelRoomRequest(id, id.toString(), "Standard", "Flex", "RO", BigDecimal.ONE, null, null, null);
        assertTrue(room.isRoomIdentifierPresent());
        assertEquals(1, room.effectiveQuantity());
        assertDoesNotThrow(() -> new OrderValidator().validateHotelReplacement(UUID.randomUUID(), BigDecimal.ONE,
                1, "2026-12-12", "2026-12-15", List.of(room)));
    }

    @Test
    void supplierMappingRejectsDisplayOnlyRoomsAndConflictingIdentifiers() {
        for (var room : List.of(
                new BookingRequest.RoomDetail(UUID.randomUUID(), "Standard", "Flex", BigDecimal.ONE, null),
                new BookingRequest.RoomDetail(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID().toString(), "Standard", "Flex", "RO", BigDecimal.ONE, 1, null, null))) {
            var request = new BookingRequest(UUID.randomUUID(), UUID.randomUUID(), BigDecimal.ONE, "RUB", null,
                    null, null, null, "2026-12-12", "2026-12-15", List.of(room), null);
            assertThrows(IllegalArgumentException.class, () -> SupplierBookingRequests.from(BookingType.HOTEL, request));
        }
    }
}
