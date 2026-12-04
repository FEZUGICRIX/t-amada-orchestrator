package com.tamada.travel.orchestrator.service.validation;

import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.HotelRoomRequest;
import com.tamada.travel.orchestrator.dto.PassengerRequest;
import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.FlightDirection;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.InsurancePlan;
import com.tamada.travel.orchestrator.model.PassengerType;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Валидатор входных параметров составного заказа и его шагов бронирования.
 */
@Component
public class OrderValidator {

    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");

    public void validateBookings(List<CreateBookingStepRequest> bookings) {
        if (bookings == null || bookings.isEmpty()) {
            throw new InvalidBookingDataException("Bookings must not be empty");
        }

        for (var booking : bookings) {
            if (booking == null || booking.type() == null) {
                throw new InvalidBookingDataException("Booking step and type must not be null");
            }
        }

        long distinctResources = bookings.stream()
                .map(CreateBookingStepRequest::resourceId)
                .distinct()
                .count();
        if (distinctResources != bookings.size()) {
            throw new InvalidBookingDataException("Booking resource IDs must not contain duplicates");
        }

        long flightCount = bookings.stream().filter(b -> b.type() == BookingType.FLIGHT).count();
        long hotelCount = bookings.stream().filter(b -> b.type() == BookingType.HOTEL).count();
        long insuranceCount = bookings.stream().filter(b -> b.type() == BookingType.INSURANCE).count();
        long transferCount = bookings.stream().filter(b -> b.type() == BookingType.TRANSFER).count();

        if (flightCount == 0) {
            throw new InvalidBookingDataException("Flight booking is mandatory for composite order");
        }
        if (flightCount > 2) {
            throw new InvalidBookingDataException("Booking types must not contain duplicates");
        }
        if (hotelCount > 1 || insuranceCount > 1 || transferCount > 1) {
            throw new InvalidBookingDataException("Booking types must not contain duplicates");
        }

        long outboundCount = bookings.stream()
                .filter(b -> b.type() == BookingType.FLIGHT && b.flightDirection() == FlightDirection.OUTBOUND)
                .count();
        if (outboundCount == 0) {
            throw new InvalidBookingDataException("OUTBOUND flight booking is mandatory for composite order");
        }
        long distinctDirections = bookings.stream()
                .filter(b -> b.type() == BookingType.FLIGHT)
                .map(CreateBookingStepRequest::flightDirection).distinct().count();
        if (distinctDirections != flightCount) {
            throw new InvalidBookingDataException("Flight directions must not contain duplicates");
        }
        if (transferCount > 0 && hotelCount == 0) {
            throw new InvalidBookingDataException("TRANSFER booking requires a HOTEL booking");
        }

        for (var booking : bookings) {
            validateBookingStep(booking);
        }
    }

    public void validateReplacement(
            List<BookingStep> steps, BookingStep target, CreateBookingStepRequest request
    ) {
        if (request.type() != target.getType()) {
            throw new InvalidBookingDataException("Replacement booking type must match the existing step type");
        }
        if (steps.stream().anyMatch(s -> s != target && request.resourceId().equals(s.getResourceId()))) {
            throw new InvalidBookingDataException("Booking resource IDs must not contain duplicates");
        }
        if (target.getType() == BookingType.FLIGHT && request.flightDirection() != target.getFlightDirection()) {
            throw new InvalidBookingDataException("Replacement flight direction must match the existing step direction");
        }
        if (target.getType() == BookingType.TRANSFER && steps.stream().noneMatch(s ->
                s.getType() == BookingType.HOTEL && s.getStatus() != BookingStatus.CANCELLED
                        && s.getStatus() != BookingStatus.CANCELLING)) {
            throw new InvalidBookingDataException("TRANSFER booking requires a HOTEL booking");
        }
        if (target.getType() == BookingType.HOTEL && steps.stream().anyMatch(s ->
                s.getType() == BookingType.TRANSFER
                        && (s.getStatus() == BookingStatus.CONFIRMED
                        || s.getStatus() == BookingStatus.PROCESSING
                        || s.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION
                        || s.getStatus() == BookingStatus.CANCELLING))) {
            throw new InvalidBookingDataException("Cancel dependent TRANSFER booking before replacing HOTEL");
        }
    }

    /**
     * Проверяет допустимость состава группы пассажиров.
     * Если список пассажиров не передан или пуст, валидация пропускается (обратная совместимость).
     * При наличии пассажиров требуется минимум один взрослый (ADULT), а количество младенцев (INFANT)
     * не может превышать количество взрослых.
     */
    public void validatePassengers(List<PassengerRequest> passengers) {
        if (passengers == null || passengers.isEmpty()) {
            return;
        }

        long adultsCount = 0;
        long infantsCount = 0;

        for (var passenger : passengers) {
            if (passenger == null) {
                throw new InvalidBookingDataException("Passenger must not be null");
            }
            if (passenger.type() == null) {
                throw new InvalidBookingDataException("Passenger type must not be null");
            }
            if (passenger.type() == PassengerType.ADULT) {
                adultsCount++;
            } else if (passenger.type() == PassengerType.INFANT) {
                infantsCount++;
            }
        }

        if (adultsCount == 0) {
            throw new InvalidBookingDataException("At least one adult passenger is required");
        }
        if (infantsCount > adultsCount) {
            throw new InvalidBookingDataException(
                    "Number of infants (" + infantsCount + ") cannot exceed number of adults (" + adultsCount + ")"
            );
        }
    }

    public void validateBookingStep(CreateBookingStepRequest booking) {
        if (booking == null) {
            throw new InvalidBookingDataException("Booking step must not be null");
        }
        if (booking.type() == null) {
            throw new InvalidBookingDataException("Booking type must not be null");
        }
        if (booking.type() != BookingType.FLIGHT && booking.flightDirection() != null) {
            throw new InvalidBookingDataException("Flight direction can only be specified for FLIGHT bookings");
        }
        if (booking.resourceId() == null) {
            throw new InvalidBookingDataException("Resource id must not be null");
        }
        if (booking.price() != null && booking.price().compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Step price must not be negative");
        }
        if (booking.type() != BookingType.HOTEL) {
            if (booking.rooms() != null && !booking.rooms().isEmpty()) {
                throw new InvalidBookingDataException("Rooms can only be specified for HOTEL bookings");
            }
            if (booking.roomsCount() != null) {
                throw new InvalidBookingDataException("Rooms count can only be specified for HOTEL bookings");
            }
            if (hasText(booking.checkIn()) || hasText(booking.checkOut())) {
                throw new InvalidBookingDataException("Check-in and check-out dates can only be specified for HOTEL bookings");
            }
        } else {
            validateHotelBooking(booking);
        }

        if (booking.type() != BookingType.FLIGHT) {
            if (hasText(booking.departureDate()) || hasText(booking.arrivalDate())) {
                throw new InvalidBookingDataException("Departure and arrival dates can only be specified for FLIGHT bookings");
            }
        } else {
            validateFlightDates(booking.departureDate(), booking.arrivalDate());
        }

        if (booking.type() != BookingType.INSURANCE) {
            if (hasText(booking.insurancePlan()) || booking.durationDays() != null) {
                throw new InvalidBookingDataException("Insurance plan and durationDays can only be specified for INSURANCE bookings");
            }
        } else {
            if (hasText(booking.insurancePlan())) {
                InsurancePlan.fromString(booking.insurancePlan());
            }
            if (booking.durationDays() != null && booking.durationDays() < 1) {
                throw new InvalidBookingDataException("Insurance durationDays must be positive");
            }
        }
    }

    /**
     * Валидирует шаг страхования по суточной формуле {@code price = dailyRate * durationDays * passengersCount}
     * на основе дат перелётов/проживания в заказе.
     */
    public InsurancePricingResult validateAndResolveInsurance(
            CreateBookingStepRequest insuranceStep,
            List<CreateBookingStepRequest> allBookings,
            List<PassengerRequest> passengers
    ) {
        if (insuranceStep == null || insuranceStep.type() != BookingType.INSURANCE) {
            return null;
        }
        Integer durationDays = calculateTripDurationDaysFromRequests(allBookings);
        int passengersCount = passengers != null ? passengers.size() : 0;
        return validateAndResolveInsurance(insuranceStep, durationDays, passengersCount);
    }

    public InsurancePricingResult validateAndResolveInsurance(
            CreateBookingStepRequest insuranceStep,
            Integer tripDurationDays,
            int passengersCount
    ) {
        if (insuranceStep == null || insuranceStep.type() != BookingType.INSURANCE) {
            return null;
        }

        boolean hasPlan = hasText(insuranceStep.insurancePlan());
        boolean hasDuration = insuranceStep.durationDays() != null;
        boolean hasPositivePrice = insuranceStep.price() != null
                && insuranceStep.price().compareTo(BigDecimal.ZERO) > 0;

        if (!hasPlan && !hasDuration && !hasPositivePrice) {
            return new InsurancePricingResult(
                    null,
                    null,
                    insuranceStep.price() != null
                            ? insuranceStep.price().setScale(2, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
            );
        }

        if (!hasPlan) {
            throw new InvalidBookingDataException("Insurance plan (BASIC or EXTENDED) is required for INSURANCE booking");
        }
        InsurancePlan plan = InsurancePlan.fromString(insuranceStep.insurancePlan());

        if (passengersCount < 1) {
            throw new InvalidBookingDataException("At least one passenger is required to calculate INSURANCE price");
        }
        if (tripDurationDays == null) {
            throw new InvalidBookingDataException(
                    "Flight or hotel dates are required to calculate trip duration for INSURANCE"
            );
        }
        if (insuranceStep.durationDays() != null && !insuranceStep.durationDays().equals(tripDurationDays)) {
            throw new InvalidBookingDataException(
                    "Insurance durationDays (" + insuranceStep.durationDays()
                            + ") does not match calculated trip duration (" + tripDurationDays + " days)"
            );
        }

        BigDecimal expectedPrice = plan.calculatePrice(tripDurationDays, passengersCount);
        if (insuranceStep.price() != null && insuranceStep.price().compareTo(expectedPrice) != 0) {
            throw new InvalidBookingDataException(
                    "Insurance step price (" + insuranceStep.price() + ") does not match expected price ("
                            + expectedPrice + ") for plan " + plan + " (" + plan.getDailyRate()
                            + " * " + tripDurationDays + " days * " + passengersCount + " passengers)"
            );
        }

        return new InsurancePricingResult(plan, tripDurationDays, expectedPrice);
    }

    public Integer calculateTripDurationDaysFromRequests(List<CreateBookingStepRequest> bookings) {
        if (bookings == null || bookings.isEmpty()) {
            return null;
        }
        List<LocalDate> dates = new ArrayList<>();
        for (CreateBookingStepRequest booking : bookings) {
            if (booking == null) {
                continue;
            }
            if (booking.type() == BookingType.FLIGHT) {
                addParsedDate(dates, booking.departureDate(), "departureDate");
                addParsedDate(dates, booking.arrivalDate(), "arrivalDate");
            } else if (booking.type() == BookingType.HOTEL) {
                addParsedDate(dates, booking.checkIn(), "checkIn");
                addParsedDate(dates, booking.checkOut(), "checkOut");
            }
        }
        return computeDurationDays(dates);
    }

    public Integer calculateTripDurationDaysFromSteps(List<BookingStep> steps) {
        if (steps == null || steps.isEmpty()) {
            return null;
        }
        List<LocalDate> dates = new ArrayList<>();
        for (BookingStep step : steps) {
            if (step == null || !step.isActiveForPricing()) {
                continue;
            }
            if (step.getType() == BookingType.FLIGHT) {
                addParsedDate(dates, step.getDepartureDate(), "departureDate");
                addParsedDate(dates, step.getArrivalDate(), "arrivalDate");
            } else if (step.getType() == BookingType.HOTEL) {
                addParsedDate(dates, step.getCheckIn(), "checkIn");
                addParsedDate(dates, step.getCheckOut(), "checkOut");
            }
        }
        return computeDurationDays(dates);
    }

    public record InsurancePricingResult(
            InsurancePlan plan,
            Integer durationDays,
            BigDecimal expectedPrice
    ) {
    }

    public void validateHotelReplacement(
            UUID resourceId,
            BigDecimal price,
            Integer roomsCount,
            String checkIn,
            String checkOut,
            List<HotelRoomRequest> rooms
    ) {
        if (resourceId == null) {
            throw new InvalidBookingDataException("Resource id must not be null");
        }
        if (price != null && price.compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Step price must not be negative");
        }
        CreateBookingStepRequest dummyHotel = new CreateBookingStepRequest(
                BookingType.HOTEL,
                resourceId,
                price,
                roomsCount,
                checkIn,
                checkOut,
                rooms
        );
        validateHotelBooking(dummyHotel);
    }

    private void validateHotelBooking(CreateBookingStepRequest booking) {
        validateHotelStayDates(booking.checkIn(), booking.checkOut());

        if (booking.rooms() == null || booking.rooms().isEmpty()) {
            throw new InvalidBookingDataException("Rooms must not be empty for HOTEL bookings");
        }

        for (HotelRoomRequest room : booking.rooms()) {
            if (room == null) {
                throw new InvalidBookingDataException("Room must not be null");
            }
            if (!room.isRoomIdentifierPresent()) {
                throw new InvalidBookingDataException("Room category, roomId, or variantId must be provided");
            }
            if (room.quantity() != null && room.quantity() < 1) {
                throw new InvalidBookingDataException("Room quantity must be positive");
            }
        }

        int totalRoomsCount = booking.rooms().stream()
                .mapToInt(HotelRoomRequest::effectiveQuantity)
                .sum();

        if (booking.roomsCount() != null && !booking.roomsCount().equals(totalRoomsCount)) {
            throw new InvalidBookingDataException(
                    "Rooms count (" + booking.roomsCount() + ") does not match total requested rooms quantity (" + totalRoomsCount + ")"
            );
        }

        BigDecimal roomsTotal = booking.rooms().stream()
                .filter(room -> room.price() != null)
                .map(room -> room.price().multiply(BigDecimal.valueOf(room.effectiveQuantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        if (booking.price() != null && booking.price().compareTo(BigDecimal.ZERO) > 0) {
            if (booking.price().compareTo(roomsTotal) != 0) {
                throw new InvalidBookingDataException(
                        "Step price (" + booking.price() + ") does not match total room price (" + roomsTotal + ")"
                );
            }
        }
    }

    private void validateHotelStayDates(String checkIn, String checkOut) {
        if (!hasText(checkIn)) {
            throw new InvalidBookingDataException("checkIn is required for HOTEL bookings");
        }
        if (!hasText(checkOut)) {
            throw new InvalidBookingDataException("checkOut is required for HOTEL bookings");
        }

        LocalDate checkInDate = parseIsoDate(checkIn.trim(), "checkIn");
        LocalDate checkOutDate = parseIsoDate(checkOut.trim(), "checkOut");

        if (!checkOutDate.isAfter(checkInDate)) {
            throw new InvalidBookingDataException("checkOut must be after checkIn");
        }
    }

    private void validateFlightDates(String departureDate, String arrivalDate) {
        LocalDate dep = hasText(departureDate) ? parseFlexibleDate(departureDate.trim(), "departureDate") : null;
        LocalDate arr = hasText(arrivalDate) ? parseFlexibleDate(arrivalDate.trim(), "arrivalDate") : null;
        if (dep != null && arr != null && arr.isBefore(dep)) {
            throw new InvalidBookingDataException("arrivalDate must not be before departureDate");
        }
    }

    private void addParsedDate(List<LocalDate> dates, String raw, String fieldName) {
        if (hasText(raw)) {
            dates.add(parseFlexibleDate(raw.trim(), fieldName));
        }
    }

    private Integer computeDurationDays(List<LocalDate> dates) {
        if (dates.isEmpty()) {
            return null;
        }
        LocalDate earliest = dates.stream().min(LocalDate::compareTo).orElseThrow();
        LocalDate latest = dates.stream().max(LocalDate::compareTo).orElseThrow();
        long days = ChronoUnit.DAYS.between(earliest, latest);
        return (int) Math.max(1L, days);
    }

    private LocalDate parseFlexibleDate(String value, String fieldName) {
        if (ISO_DATE_PATTERN.matcher(value).matches()) {
            return parseIsoDate(value, fieldName);
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toLocalDate();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toLocalDate();
        } catch (DateTimeParseException ex) {
            throw new InvalidBookingDataException(fieldName + " must be a valid YYYY-MM-DD or ISO-8601 date");
        }
    }

    private LocalDate parseIsoDate(String value, String fieldName) {
        if (!ISO_DATE_PATTERN.matcher(value).matches()) {
            throw new InvalidBookingDataException(fieldName + " must be in YYYY-MM-DD format");
        }
        try {
            return LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException ex) {
            throw new InvalidBookingDataException(fieldName + " must be a valid YYYY-MM-DD date");
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
