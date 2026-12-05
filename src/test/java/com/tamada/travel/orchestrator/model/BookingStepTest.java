package com.tamada.travel.orchestrator.model;

import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BookingStepTest {

    @Test
    void replacementRetainsStayDatesWhenOmitted() {
        BookingStep step = new BookingStep(CompositeOrder.create(), BookingType.HOTEL, UUID.randomUUID());
        step.setStayDates("2026-12-10", "2026-12-15");
        step.replace(UUID.randomUUID(), java.math.BigDecimal.TEN);
        assertEquals("2026-12-10", step.getCheckIn());
        assertEquals("2026-12-15", step.getCheckOut());
    }

    @Test
    void shouldPreserveCancellationInfoWhenNewValuesAreBlankOrNull() {
        BookingStep step = createStep();
        step.markSkipped(" original reason ", " original message ");
        step.markSkipped(null, " ");
        assertEquals(BookingStatus.PENDING, step.getStatus());

        step.cancelPendingOrFailed(" ", null);

        assertEquals(BookingStatus.CANCELLED, step.getStatus());
        assertEquals(" original reason ", step.getCancellationReason());
        assertEquals(" original message ", step.getUserMessage());
    }

    @Test
    void shouldOnlyClearProposedPriceWhenCancelledDirectly() {
        BookingStep direct = createStep();
        direct.startProcessing();
        direct.awaitPriceConfirmation(null, new BigDecimal("120.00"));
        direct.cancelPendingOrFailed("direct reason", "direct message");
        assertNull(direct.getProposedPrice());
        assertEquals("direct reason", direct.getCancellationReason());
        assertEquals("direct message", direct.getUserMessage());

        BookingStep compensated = createStep();
        compensated.startProcessing();
        compensated.awaitPriceConfirmation("external-id", new BigDecimal("120.00"));
        compensated.markSkipped("original reason", "original message");
        compensated.startCancelling(null);
        compensated.cancel(null, " ");

        assertEquals(BookingStatus.CANCELLED, compensated.getStatus());
        assertEquals(new BigDecimal("120.00"), compensated.getProposedPrice());
        assertEquals("original reason", compensated.getCancellationReason());
        assertEquals("original message", compensated.getUserMessage());
    }

    @Test
    void shouldCreateBookingStepWithPendingStatus() {
        CompositeOrder order = CompositeOrder.create();

        UUID resourceId = UUID.randomUUID();

        BookingStep step = new BookingStep(order, BookingType.FLIGHT, resourceId);

        assertEquals(BookingType.FLIGHT, step.getType());
        assertEquals(resourceId, step.getResourceId());
        assertEquals(BookingStatus.PENDING, step.getStatus());
        assertEquals(new BigDecimal("0.00"), step.getPrice());
        assertSame(order, step.getCompositeOrder());
    }

    @Test
    void shouldCreateBookingStepWithExplicitPrice() {
        CompositeOrder order = CompositeOrder.create();
        UUID resourceId = UUID.randomUUID();

        BookingStep step = new BookingStep(order, BookingType.FLIGHT, resourceId, new BigDecimal("12500.50"));

        assertEquals(new BigDecimal("12500.50"), step.getPrice());
    }

    @Test
    void shouldRejectNegativePrice() {
        CompositeOrder order = CompositeOrder.create();
        UUID resourceId = UUID.randomUUID();

        assertThrows(
                InvalidBookingDataException.class,
                () -> new BookingStep(order, BookingType.FLIGHT, resourceId, new BigDecimal("-10.00"))
        );
    }

    @Test
    void shouldStartProcessing() {
        BookingStep step = createStep();

        step.startProcessing();

        assertEquals(BookingStatus.PROCESSING, step.getStatus());
    }

    @Test
    void shouldConfirmBooking() {
        BookingStep step = createStep();

        step.startProcessing();
        step.confirm("flight-123");

        assertEquals(BookingStatus.CONFIRMED, step.getStatus());
        assertEquals("flight-123", step.getExternalId());
    }

    @Test
    void shouldFailBooking() {
        BookingStep step = createStep();

        step.startProcessing();
        step.fail();

        assertEquals(BookingStatus.FAILED, step.getStatus());
    }

    @Test
    void shouldCancelConfirmedBooking() {
        BookingStep step = createStep();

        step.startProcessing();
        step.confirm("flight-123");
        step.startCancelling();
        step.cancel();

        assertEquals(BookingStatus.CANCELLED, step.getStatus());
    }

    @Test
    void shouldRejectConfirmFromPendingStatus() {
        BookingStep step = createStep();

        assertThrows(
                InvalidStateTransitionException.class,
                () -> step.confirm("flight-123"));
    }

    @Test
    void shouldRejectFailFromPendingStatus() {
        BookingStep step = createStep();

        assertThrows(
                InvalidStateTransitionException.class,
                step::fail);
    }

    @Test
    void shouldRejectCancellationFromPendingStatus() {
        BookingStep step = createStep();

        assertThrows(
                InvalidStateTransitionException.class,
                step::startCancelling);
    }

    @Test
    void shouldRejectEmptyExternalId() {
        BookingStep step = createStep();

        step.startProcessing();

        assertThrows(
                InvalidBookingDataException.class,
                () -> step.confirm(""));
    }

    @Test
    void shouldRejectNullExternalId() {
        BookingStep step = createStep();

        step.startProcessing();

        assertThrows(
                InvalidBookingDataException.class,
                () -> step.confirm(null));
    }

    private BookingStep createStep() {
        return new BookingStep(
                CompositeOrder.create(),
                BookingType.FLIGHT,
                UUID.randomUUID());
    }

    @Test
    void shouldStartFirstPendingBookingStep() {
        CompositeOrder order = CompositeOrder.create();

        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());

        order.startProcessing();

        BookingStep step = order.startNextBookingStep().orElseThrow();

        assertEquals(BookingType.FLIGHT, step.getType());
        assertEquals(BookingStatus.PROCESSING, step.getStatus());

        assertEquals(
                BookingStatus.PENDING,
                order.getBookingSteps().get(1).getStatus());
    }

    @Test
    void shouldNotStartNextBookingStepWhileAnotherIsProcessing() {
        CompositeOrder order = CompositeOrder.create();

        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());

        order.startProcessing();

        BookingStep firstStep = order.startNextBookingStep().orElseThrow();

        assertTrue(order.startNextBookingStep().isEmpty());
        assertEquals(BookingStatus.PROCESSING, firstStep.getStatus());
        assertEquals(
                BookingStatus.PENDING,
                order.getBookingSteps().get(1).getStatus());
    }

    @Test
    void shouldStartNextPendingBookingStep() {
        CompositeOrder order = CompositeOrder.create();

        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());
        order.addBookingStep(BookingType.HOTEL, UUID.randomUUID());

        order.startProcessing();

        BookingStep firstStep = order.startNextBookingStep().orElseThrow();
        firstStep.confirm("flight-123");

        BookingStep secondStep = order.startNextBookingStep().orElseThrow();

        assertEquals(BookingType.HOTEL, secondStep.getType());
        assertEquals(BookingStatus.PROCESSING, secondStep.getStatus());
    }

    @Test
    void shouldReturnEmptyWhenNoPendingSteps() {
        CompositeOrder order = CompositeOrder.create();

        order.addBookingStep(BookingType.FLIGHT, UUID.randomUUID());

        order.startProcessing();

        BookingStep step = order.startNextBookingStep().orElseThrow();
        step.confirm("flight-123");

        assertTrue(order.startNextBookingStep().isEmpty());
    }

    @Test
    void shouldAddRoomsToHotelBookingStepAndRecalculatePrice() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotelStep = new BookingStep(order, BookingType.HOTEL, UUID.randomUUID());

        hotelStep.addRoom("Deluxe", "Breakfast Included", new BigDecimal("12000.00"), "Free cancellation");
        hotelStep.addRoom("Standard", "Room Only", new BigDecimal("7000.00"), "Non-refundable");

        assertEquals(2, hotelStep.getRoomsCount());
        assertEquals(2, hotelStep.getRooms().size());

        hotelStep.recalculatePriceFromRooms();
        assertEquals(new BigDecimal("19000.00"), hotelStep.getPrice());

        HotelRoom firstRoom = hotelStep.getRooms().get(0);
        assertEquals("Deluxe", firstRoom.getCategory());
        assertEquals("Breakfast Included", firstRoom.getTariff());
        assertEquals(new BigDecimal("12000.00"), firstRoom.getPrice());
        assertEquals("Free cancellation", firstRoom.getStayConditions());
        assertSame(hotelStep, firstRoom.getBookingStep());
    }

    @Test
    void shouldRejectAddingRoomsToNonHotelStep() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep flightStep = new BookingStep(order, BookingType.FLIGHT, UUID.randomUUID());

        assertThrows(
                InvalidBookingDataException.class,
                () -> flightStep.addRoom("Standard", "Base", new BigDecimal("5000.00"), "Conditions")
        );
    }

    @Test
    void shouldValidateHotelRoomParameters() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotelStep = new BookingStep(order, BookingType.HOTEL, UUID.randomUUID());

        assertThrows(
                InvalidBookingDataException.class,
                () -> hotelStep.addRoom("", "Tariff", new BigDecimal("5000.00"), null)
        );
        assertThrows(
                InvalidBookingDataException.class,
                () -> hotelStep.addRoom("Category", "", new BigDecimal("5000.00"), null)
        );
        assertThrows(
                InvalidBookingDataException.class,
                () -> hotelStep.addRoom("Category", "Tariff", new BigDecimal("-100.00"), null)
        );
    }

    @Test
    void shouldResetToPendingFromProcessing() {
        BookingStep step = createStep();
        step.startProcessing();
        assertEquals(BookingStatus.PROCESSING, step.getStatus());

        step.resetToPending();
        assertEquals(BookingStatus.PENDING, step.getStatus());
    }

    @Test
    void shouldRejectResetToPendingFromOtherStatuses() {
        BookingStep step = createStep();
        assertThrows(InvalidStateTransitionException.class, step::resetToPending);

        step.startProcessing();
        step.confirm("flight-123");
        assertThrows(InvalidStateTransitionException.class, step::resetToPending);
    }

    @Test
    void shouldStoreRoomVariantMealTypeAndCancellationPolicy() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotelStep = new BookingStep(order, BookingType.HOTEL, UUID.randomUUID());

        hotelStep.addRoom(
                "  var-deluxe-bb-flex  ",
                "Deluxe",
                "Гибкий с завтраком",
                "  BB  ",
                new BigDecimal("14500.00"),
                "  Бесплатная отмена до 14:00 дня заезда  ",
                "Заезд с 14:00"
        );
        hotelStep.addRoom(
                "   ",
                "Standard",
                "Невозвратный",
                "",
                new BigDecimal("9000.00"),
                null,
                null
        );

        HotelRoom first = hotelStep.getRooms().get(0);
        assertEquals("var-deluxe-bb-flex", first.getVariantId());
        assertEquals("Deluxe", first.getCategory());
        assertEquals("Гибкий с завтраком", first.getTariff());
        assertEquals("BB", first.getMealType());
        assertEquals(new BigDecimal("14500.00"), first.getPrice());
        assertEquals("Бесплатная отмена до 14:00 дня заезда", first.getCancellationPolicy());
        assertEquals("Заезд с 14:00", first.getStayConditions());

        HotelRoom second = hotelStep.getRooms().get(1);
        assertNull(second.getVariantId());
        assertNull(second.getMealType());
        assertNull(second.getCancellationPolicy());
        assertEquals(1, second.getQuantity());
    }

    @Test
    void shouldRecalculatePriceAndRoomsCountWithQuantityAndStayDates() {
        CompositeOrder order = CompositeOrder.create();
        BookingStep hotelStep = new BookingStep(order, BookingType.HOTEL, UUID.randomUUID());
        UUID roomId = UUID.randomUUID();

        hotelStep.setStayDates("2026-12-10", "2026-12-15");
        hotelStep.addRoom(
                roomId,
                roomId.toString(),
                "Люкс",
                "С завтраком",
                "BB",
                new BigDecimal("10000.00"),
                2,
                "Бесплатная отмена",
                "Условия"
        );
        hotelStep.addRoom("Стандарт", "Базовый", new BigDecimal("5000.00"), null);
        hotelStep.recalculatePriceFromRooms();

        assertEquals("2026-12-10", hotelStep.getCheckIn());
        assertEquals("2026-12-15", hotelStep.getCheckOut());
        assertEquals(3, hotelStep.getRoomsCount());
        assertEquals(new BigDecimal("25000.00"), hotelStep.getPrice());
        assertEquals(roomId, hotelStep.getRooms().get(0).getRoomId());
    }

    @Test
    void shouldIncrementIdempotencyEpochOnReplaceAndPreserveOnResetToPending() {
        CompositeOrder order = CompositeOrder.create();
        UUID resourceId = UUID.randomUUID();
        BookingStep step = new BookingStep(order, BookingType.HOTEL, resourceId, new BigDecimal("10000.00"));
        assertEquals(0, step.getIdempotencyEpoch());

        // Saga Recovery resets PROCESSING -> PENDING without changing idempotencyEpoch
        step.startProcessing();
        step.resetToPending();
        assertEquals(0, step.getIdempotencyEpoch());

        // Replacing even with the same resourceId (e.g., new dates/rooms) increments idempotencyEpoch
        step.replace(resourceId, new BigDecimal("11000.00"), "2026-12-10", "2026-12-12");
        assertEquals(1, step.getIdempotencyEpoch());

        // Price change without externalId rebooks at new price -> increments idempotencyEpoch
        step.startProcessing();
        step.awaitPriceConfirmation(null, new BigDecimal("12000.00"));
        step.confirmPriceChange();
        assertEquals(BookingStatus.PENDING, step.getStatus());
        assertEquals(2, step.getIdempotencyEpoch());
    }
}
