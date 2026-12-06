package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.dto.CreateBookingStepRequest;
import com.tamada.travel.orchestrator.dto.CreateOrderRequest;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.service.validation.OrderValidator;

import java.math.BigDecimal;

/** Builds a validated order without persistence, transaction or event side effects. */
final class OrderRequestAssembler {

    private final OrderValidator validator;

    OrderRequestAssembler(OrderValidator validator) {
        this.validator = validator;
    }

    CompositeOrder assemble(CreateOrderRequest request) {
        validator.validateBookings(request.bookings());
        validator.validatePassengers(request.passengers());

        CompositeOrder order = CompositeOrder.create();
        for (var booking : request.bookings()) {
            addBooking(order, booking, request);
        }
        order.recalculatePricing();

        if (request.passengers() != null) {
            for (var passenger : request.passengers()) {
                order.addPassenger(
                        passenger.type(), passenger.firstName(), passenger.lastName(), passenger.birthDate(),
                        passenger.citizenship(), passenger.documentType(), passenger.documentNumber()
                );
            }
        }
        if (request.customerContact() != null) {
            order.setCustomerContact(request.customerContact().phone(), request.customerContact().email());
        }
        return order;
    }

    private void addBooking(CompositeOrder order, CreateBookingStepRequest booking, CreateOrderRequest request) {
        BigDecimal price;
        OrderValidator.InsurancePricingResult insurance = null;
        if (booking.type() == BookingType.INSURANCE) {
            insurance = validator.validateAndResolveInsurance(booking, request.bookings(), request.passengers());
            price = insurance.expectedPrice();
        } else {
            price = resolveStepPrice(booking);
        }
        var step = order.addBookingStep(booking.type(), booking.resourceId(), price);

        if (booking.type() == BookingType.FLIGHT) {
            step.setFlightDates(booking.departureDate(), booking.arrivalDate());
            step.setFlightDirection(booking.flightDirection());
        } else if (booking.type() == BookingType.TRANSFER) {
            step.setTransferDetails(booking.destinationAddress(), booking.outboundTime(),
                    booking.returnTime(), booking.transferRouteType());
        } else if (booking.type() == BookingType.INSURANCE) {
            step.setInsuranceDetails(insurance.plan(), insurance.durationDays());
        } else if (booking.type() == BookingType.HOTEL) {
            step.setStayDates(booking.checkIn(), booking.checkOut());
            if (booking.rooms() != null && !booking.rooms().isEmpty()) {
                for (var room : booking.rooms()) {
                    step.addRoom(
                            room.roomId(), room.variantId(), room.effectiveCategory(), room.effectiveTariff(),
                            room.mealType(), room.price(), room.effectiveQuantity(),
                            room.cancellationPolicy(), room.stayConditions()
                    );
                }
                step.recalculatePriceFromRooms();
            }
        }
    }

    static BigDecimal resolveStepPrice(CreateBookingStepRequest booking) {
        BigDecimal price = booking.price() != null ? booking.price() : BigDecimal.ZERO;
        if (booking.type() == BookingType.HOTEL && booking.rooms() != null && !booking.rooms().isEmpty()) {
            BigDecimal roomsTotal = booking.rooms().stream()
                    .filter(room -> room.price() != null)
                    .map(room -> room.price().multiply(BigDecimal.valueOf(room.effectiveQuantity())))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (price.compareTo(BigDecimal.ZERO) == 0) {
                return roomsTotal;
            }
        }
        return price;
    }
}
