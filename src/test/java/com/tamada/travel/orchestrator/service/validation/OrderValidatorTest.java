package com.tamada.travel.orchestrator.service.validation;

import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.HotelRoomRequest;
import com.tamada.travel.orchestrator.dto.PassengerRequest;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.FlightDirection;
import com.tamada.travel.orchestrator.model.PassengerType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderValidatorTest {

    private OrderValidator validator;

    @BeforeEach
    void setUp() {
        validator = new OrderValidator();
    }

    @Test
    void shouldAcceptValidBookings() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                validHotelStep(UUID.randomUUID(), new BigDecimal("10000.00"))
        );

        assertDoesNotThrow(() -> validator.validateBookings(bookings));
    }

    @Test
    void shouldAcceptHotelReplacementWithMultipleRooms() {
        assertDoesNotThrow(() -> validator.validateHotelReplacement(
                UUID.randomUUID(), new BigDecimal("300.00"), 2,
                "2026-12-10", "2026-12-15", List.of(
                        catalogRoom("Standard", "Basic", new BigDecimal("100.00")),
                        catalogRoom("Suite", "Basic", new BigDecimal("200.00")))));
    }

    @ParameterizedTest
    @MethodSource("invalidHotelReplacements")
    void shouldPreserveHotelReplacementValidationErrors(
            UUID resourceId, BigDecimal price, Integer roomsCount,
            String checkIn, String checkOut, List<HotelRoomRequest> rooms, String message
    ) {
        var error = assertThrows(InvalidBookingDataException.class,
                () -> validator.validateHotelReplacement(resourceId, price, roomsCount, checkIn, checkOut, rooms));

        assertEquals(message, error.getMessage());
    }

    private static Stream<Arguments> invalidHotelReplacements() {
        UUID resourceId = UUID.randomUUID();
        var rooms = List.of(catalogRoom("Standard", "Basic", new BigDecimal("100.00")));
        return Stream.of(
                Arguments.of(null, BigDecimal.ONE.negate(), 2, null, null, null,
                        "Resource id must not be null"),
                Arguments.of(resourceId, BigDecimal.ONE.negate(), 2, null, null, null,
                        "Step price must not be negative"),
                Arguments.of(resourceId, BigDecimal.ZERO, 2, null, null, null,
                        "checkIn is required for HOTEL bookings"),
                Arguments.of(resourceId, BigDecimal.ZERO, 2, "2026-12-10", "2026-12-10", null,
                        "checkOut must be after checkIn"),
                Arguments.of(resourceId, BigDecimal.ZERO, 2, "2026-12-10", "2026-12-15", List.of(),
                        "Rooms must not be empty for HOTEL bookings"),
                Arguments.of(resourceId, new BigDecimal("200.00"), 2, "2026-12-10", "2026-12-15", rooms,
                        "Rooms count (2) does not match total requested rooms quantity (1)"),
                Arguments.of(resourceId, new BigDecimal("200.00"), 1, "2026-12-10", "2026-12-15", rooms,
                        "Step price (200.00) does not match total room price (100.00)")
        );
    }

    @Test
    void shouldAcceptTwoFlightsInOneOrder() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID(), FlightDirection.RETURN)
        );

        assertDoesNotThrow(() -> validator.validateBookings(bookings));
    }

    @Test
    void shouldRejectMoreThanTwoFlights() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID())
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(bookings)
        );
        assertTrue(ex.getMessage().contains("duplicates"));
    }

    @Test
    void shouldRejectNullOrEmptyBookings() {
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(null));
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(Collections.emptyList()));
    }

    @Test
    void shouldRejectDuplicateResourceIds() {
        UUID resourceId = UUID.randomUUID();
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, resourceId),
                new CreateBookingStepRequest(BookingType.HOTEL, resourceId)
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(bookings)
        );
        assertTrue(ex.getMessage().contains("resource IDs must not contain duplicates"));
    }

    @Test
    void shouldRejectOrderWithoutFlight() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.HOTEL, UUID.randomUUID())
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(bookings)
        );
        assertTrue(ex.getMessage().contains("Flight booking is mandatory"));
    }

    @Test
    void shouldRejectDuplicateHotelType() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.HOTEL, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.HOTEL, UUID.randomUUID())
        );

        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(bookings));
    }

    @Test
    void shouldRejectDuplicateInsuranceType() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.INSURANCE, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.INSURANCE, UUID.randomUUID())
        );

        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(bookings));
    }

    @Test
    void shouldRejectDuplicateTransferType() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.TRANSFER, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.TRANSFER, UUID.randomUUID())
        );

        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(bookings));
    }

    @Test
    void shouldRejectRoomsOnNonHotelStep() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(
                        BookingType.FLIGHT,
                        UUID.randomUUID(),
                        new BigDecimal("10000.00"),
                        1,
                        List.of(catalogRoom("Люкс", "С завтраком", new BigDecimal("10000.00")))
                )
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(bookings)
        );
        assertTrue(ex.getMessage().contains("Rooms can only be specified for HOTEL"));
    }

    @Test
    void shouldRejectRoomsCountMismatch() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(
                        BookingType.HOTEL,
                        UUID.randomUUID(),
                        new BigDecimal("20000.00"),
                        3,
                        "2026-12-10",
                        "2026-12-15",
                        List.of(
                                catalogRoom("Люкс", "Тариф", new BigDecimal("10000.00")),
                                catalogRoom("Стандарт", "Тариф", new BigDecimal("10000.00"))
                        )
                )
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(bookings)
        );
        assertTrue(ex.getMessage().contains("does not match total requested rooms quantity"));
    }

    @Test
    void shouldRejectRoomsPriceMismatch() {
        List<CreateBookingStepRequest> bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(
                        BookingType.HOTEL,
                        UUID.randomUUID(),
                        new BigDecimal("15000.00"),
                        2,
                        "2026-12-10",
                        "2026-12-15",
                        List.of(
                                catalogRoom("Люкс", "Тариф", new BigDecimal("10000.00")),
                                catalogRoom("Стандарт", "Тариф", new BigDecimal("10000.00"))
                        )
                )
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(bookings)
        );
        assertTrue(ex.getMessage().contains("does not match total room price"));
    }

    @Test
    void shouldCalculateRoomsCountAndPriceConsideringQuantity() {
        List<HotelRoomRequest> rooms = List.of(
                new HotelRoomRequest(
                        UUID.randomUUID(),
                        null,
                        "Люкс",
                        "С завтраком",
                        "BB",
                        new BigDecimal("10000.00"),
                        2,
                        null,
                        null
                ),
                new HotelRoomRequest(
                        UUID.randomUUID(),
                        null,
                        "Стандарт",
                        "Базовый",
                        "RO",
                        new BigDecimal("5000.00"),
                        1,
                        null,
                        null
                )
        );

        CreateBookingStepRequest hotel = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("25000.00"),
                3,
                "2026-12-10",
                "2026-12-15",
                rooms
        );

        assertDoesNotThrow(() -> validator.validateBookings(List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                hotel
        )));
    }

    @Test
    void shouldRejectHotelWithoutRoomsOrStayDates() {
        CreateBookingStepRequest flight = new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID());

        InvalidBookingDataException noCheckIn = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(List.of(
                        flight,
                        new CreateBookingStepRequest(
                                BookingType.HOTEL,
                                UUID.randomUUID(),
                                new BigDecimal("10000.00"),
                                1,
                                null,
                                "2026-12-15",
                                List.of(catalogRoom("Стандарт", "Тариф", new BigDecimal("10000.00")))
                        )
                ))
        );
        assertTrue(noCheckIn.getMessage().contains("checkIn"));

        InvalidBookingDataException checkOutBeforeCheckIn = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(List.of(
                        flight,
                        new CreateBookingStepRequest(
                                BookingType.HOTEL,
                                UUID.randomUUID(),
                                new BigDecimal("10000.00"),
                                1,
                                "2026-12-15",
                                "2026-12-15",
                                List.of(catalogRoom("Стандарт", "Тариф", new BigDecimal("10000.00")))
                        )
                ))
        );
        assertTrue(checkOutBeforeCheckIn.getMessage().contains("checkOut must be after checkIn"));

        InvalidBookingDataException emptyRooms = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(List.of(
                        flight,
                        new CreateBookingStepRequest(
                                BookingType.HOTEL,
                                UUID.randomUUID(),
                                new BigDecimal("10000.00"),
                                null,
                                "2026-12-10",
                                "2026-12-15",
                                List.of()
                        )
                ))
        );
        assertTrue(emptyRooms.getMessage().contains("Rooms must not be empty"));
    }

    @Test
    void shouldRejectStayDatesOnNonHotelStep() {
        CreateBookingStepRequest flightWithDates = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                null,
                "2026-12-10",
                "2026-12-15",
                null
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateBookings(List.of(flightWithDates))
        );
        assertTrue(ex.getMessage().contains("Check-in and check-out dates can only be specified for HOTEL"));
    }

    @Test
    void shouldAcceptNullOrEmptyPassengers() {
        assertDoesNotThrow(() -> validator.validatePassengers(null));
        assertDoesNotThrow(() -> validator.validatePassengers(Collections.emptyList()));
    }

    @Test
    void shouldAcceptValidPassengerGroup() {
        List<PassengerRequest> passengers = List.of(
                passenger(PassengerType.ADULT),
                passenger(PassengerType.CHILD),
                passenger(PassengerType.INFANT)
        );

        assertDoesNotThrow(() -> validator.validatePassengers(passengers));
    }

    @Test
    void shouldRejectPassengerGroupWithoutAdult() {
        List<PassengerRequest> passengers = List.of(
                passenger(PassengerType.CHILD),
                passenger(PassengerType.INFANT)
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validatePassengers(passengers)
        );
        assertTrue(ex.getMessage().contains("adult"));
    }

    @Test
    void shouldRejectPassengerGroupWhenInfantsExceedAdults() {
        List<PassengerRequest> passengers = List.of(
                passenger(PassengerType.ADULT),
                passenger(PassengerType.INFANT),
                passenger(PassengerType.INFANT)
        );

        InvalidBookingDataException ex = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validatePassengers(passengers)
        );
        assertTrue(ex.getMessage().contains("infants"));
    }

    @Test
    void shouldRejectNullPassengerOrNullType() {
        assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validatePassengers(Arrays.asList((PassengerRequest) null))
        );
        assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validatePassengers(List.of(passenger(null)))
        );
    }

    @Test
    void shouldAcceptSearchGroupTotalWithChildDiscountAndFreeInfant() {
        var hotel = new CreateBookingStepRequest(BookingType.HOTEL, UUID.randomUUID(),
                new BigDecimal("12000.00"), 1, "2026-12-10", "2026-12-16",
                List.of(catalogRoom("Standard", "Basic", new BigDecimal("12000.00"))));
        var insurance = new CreateBookingStepRequest(BookingType.INSURANCE, UUID.randomUUID(),
                new BigDecimal("892.50"), null, null, null, null, null, null, "BASIC", 7);
        var result = validator.validateAndResolveInsurance(insurance, List.of(hotel, insurance),
                List.of(passenger(PassengerType.ADULT), passenger(PassengerType.CHILD), passenger(PassengerType.INFANT)));
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("892.50"), result.expectedPrice());
        org.junit.jupiter.api.Assertions.assertEquals(7, result.durationDays());
    }

    @Test
    void shouldValidateBasicAndExtendedInsuranceByDailyFormulaFromStayDates() {
        List<PassengerRequest> twoPassengers = List.of(
                passenger(PassengerType.ADULT),
                passenger(PassengerType.CHILD)
        );
        CreateBookingStepRequest flight = new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID());
        CreateBookingStepRequest hotel = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("12000.00"),
                1,
                "2026-12-10",
                "2026-12-16",
                List.of(catalogRoom("Стандарт", "Базовый", new BigDecimal("12000.00")))
        );

        CreateBookingStepRequest basicInsurance = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                new BigDecimal("892.50"),
                null, null, null, null,
                null, null, "BASIC", 7
        );
        var basicResult = validator.validateAndResolveInsurance(
                basicInsurance, List.of(flight, hotel, basicInsurance), twoPassengers
        );
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("892.50"), basicResult.expectedPrice());
        org.junit.jupiter.api.Assertions.assertEquals(7, basicResult.durationDays());

        CreateBookingStepRequest extendedInsurance = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                new BigDecimal("1071.00"),
                null, null, null, null,
                null, null, "EXTENDED", null
        );
        var extendedResult = validator.validateAndResolveInsurance(
                extendedInsurance, List.of(flight, hotel, extendedInsurance), twoPassengers
        );
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("1071.00"), extendedResult.expectedPrice());
        org.junit.jupiter.api.Assertions.assertEquals(7, extendedResult.durationDays());
    }

    @Test
    void shouldValidateInsuranceDurationFromFlightDatesWithoutHotel() {
        List<PassengerRequest> twoPassengers = List.of(
                passenger(PassengerType.ADULT),
                passenger(PassengerType.ADULT)
        );
        CreateBookingStepRequest outboundFlight = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                null, null, null, null,
                "2026-12-10T08:00:00Z", "2026-12-10T12:00:00Z", null, null
        );
        CreateBookingStepRequest returnFlight = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                null, null, null, null,
                "2026-12-16", "2026-12-16", null, null
        );
        CreateBookingStepRequest insurance = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                null,
                null, null, null, null,
                null, null, "BASIC", null
        );

        var result = validator.validateAndResolveInsurance(
                insurance, List.of(outboundFlight, returnFlight, insurance), twoPassengers
        );
        org.junit.jupiter.api.Assertions.assertEquals(7, result.durationDays());
        org.junit.jupiter.api.Assertions.assertEquals(new BigDecimal("1050.00"), result.expectedPrice());
    }

    @Test
    void shouldRejectTamperedInsurancePriceOrDurationOrMissingPlan() {
        List<PassengerRequest> twoPassengers = List.of(
                passenger(PassengerType.ADULT),
                passenger(PassengerType.ADULT)
        );
        CreateBookingStepRequest hotel = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("12000.00"),
                1,
                "2026-12-10",
                "2026-12-16",
                List.of(catalogRoom("Стандарт", "Базовый", new BigDecimal("12000.00")))
        );

        CreateBookingStepRequest tamperedPrice = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                new BigDecimal("100.00"),
                null, null, null, null,
                null, null, "BASIC", null
        );
        InvalidBookingDataException priceEx = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateAndResolveInsurance(
                        tamperedPrice, List.of(hotel, tamperedPrice), twoPassengers
                )
        );
        assertTrue(priceEx.getMessage().contains("1050.00"));

        CreateBookingStepRequest tamperedDuration = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                new BigDecimal("150.00"),
                null, null, null, null,
                null, null, "BASIC", 1
        );
        InvalidBookingDataException durationEx = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateAndResolveInsurance(
                        tamperedDuration, List.of(hotel, tamperedDuration), twoPassengers
                )
        );
        assertTrue(durationEx.getMessage().contains("durationDays"));

        CreateBookingStepRequest missingPlan = new CreateBookingStepRequest(
                BookingType.INSURANCE,
                UUID.randomUUID(),
                new BigDecimal("900.00")
        );
        InvalidBookingDataException planEx = assertThrows(
                InvalidBookingDataException.class,
                () -> validator.validateAndResolveInsurance(
                        missingPlan, List.of(hotel, missingPlan), twoPassengers
                )
        );
        assertTrue(planEx.getMessage().contains("Insurance plan"));
    }

    @Test
    void shouldRejectFlightDatesOnNonFlightAndInsuranceFieldsOnNonInsurance() {
        CreateBookingStepRequest hotelWithFlightDates = new CreateBookingStepRequest(
                BookingType.HOTEL,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                1, "2026-12-10", "2026-12-15",
                List.of(catalogRoom("Стандарт", "Базовый", new BigDecimal("10000.00"))),
                "2026-12-10", null, null, null
        );
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookingStep(hotelWithFlightDates));

        CreateBookingStepRequest flightWithInsurancePlan = new CreateBookingStepRequest(
                BookingType.FLIGHT,
                UUID.randomUUID(),
                new BigDecimal("10000.00"),
                null, null, null, null,
                null, null, "BASIC", null
        );
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookingStep(flightWithInsurancePlan));
    }

    @Test
    void shouldRequireOutboundEvenWhenReturnExists() {
        var bookings = List.of(new CreateBookingStepRequest(
                BookingType.FLIGHT, UUID.randomUUID(), FlightDirection.RETURN));
        var error = assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(bookings));
        assertTrue(error.getMessage().contains("OUTBOUND"));
    }

    @Test
    void shouldRejectDuplicateFlightDirections() {
        var bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()));
        var error = assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(bookings));
        assertTrue(error.getMessage().contains("directions must not contain duplicates"));
    }

    @Test
    void shouldRequireHotelForTransfer() {
        var bookings = List.of(
                new CreateBookingStepRequest(BookingType.FLIGHT, UUID.randomUUID()),
                new CreateBookingStepRequest(BookingType.TRANSFER, UUID.randomUUID()));
        var error = assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(bookings));
        assertTrue(error.getMessage().contains("TRANSFER booking requires a HOTEL"));
        assertDoesNotThrow(() -> validator.validateBookings(List.of(bookings.get(0), bookings.get(1),
                validHotelStep(UUID.randomUUID(), BigDecimal.ZERO))));
    }

    @Test
    void shouldRejectFlightDirectionOnOtherServices() {
        var booking = new CreateBookingStepRequest(BookingType.TRANSFER, UUID.randomUUID(), FlightDirection.RETURN);
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookingStep(booking));
    }

    @Test
    void shouldRejectNullStepAndTypeWithoutNullPointerException() {
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(Arrays.asList((CreateBookingStepRequest) null)));
        assertThrows(InvalidBookingDataException.class, () -> validator.validateBookings(List.of(
                new CreateBookingStepRequest(null, UUID.randomUUID()))));
    }

    @Test
    void shouldDeserializeFlightDirectionsAndDefaultLegacyRequests() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        var outbound = mapper.readValue("{\"type\":\"FLIGHT\",\"resourceId\":\"" + UUID.randomUUID() + "\"}",
                CreateBookingStepRequest.class);
        var returnFlight = mapper.readValue("{\"type\":\"FLIGHT\",\"resourceId\":\"" + UUID.randomUUID()
                + "\",\"flightDirection\":\"RETURN\"}", CreateBookingStepRequest.class);
        org.junit.jupiter.api.Assertions.assertEquals(FlightDirection.OUTBOUND, outbound.flightDirection());
        org.junit.jupiter.api.Assertions.assertEquals(FlightDirection.RETURN, returnFlight.flightDirection());
        assertDoesNotThrow(() -> validator.validateBookings(List.of(returnFlight, outbound)));
    }

    private CreateBookingStepRequest validHotelStep(UUID hotelId, BigDecimal price) {
        return new CreateBookingStepRequest(
                BookingType.HOTEL,
                hotelId,
                price,
                1,
                "2026-12-10",
                "2026-12-15",
                List.of(catalogRoom("Стандарт", "Базовый", price))
        );
    }

    private PassengerRequest passenger(PassengerType type) {
        return new PassengerRequest(
                type,
                "Иван",
                "Иванов",
                LocalDate.of(1990, 1, 1),
                "Россия",
                "Паспорт РФ",
                "1234 567890"
        );
    }
    private static HotelRoomRequest catalogRoom(String category, String tariff, BigDecimal price) {
        return new HotelRoomRequest(UUID.randomUUID(), null, category, tariff, null, price, 1, null, null);
    }

}
