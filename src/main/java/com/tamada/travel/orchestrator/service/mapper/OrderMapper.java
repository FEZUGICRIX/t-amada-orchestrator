package com.tamada.travel.orchestrator.service.mapper;

import com.tamada.travel.orchestrator.dto.BookingStepResponse;
import com.tamada.travel.orchestrator.dto.CustomerContactResponse;
import com.tamada.travel.orchestrator.dto.HotelRoomResponse;
import com.tamada.travel.orchestrator.dto.OrderOperationHistoryResponse;
import com.tamada.travel.orchestrator.dto.OrderResponse;
import com.tamada.travel.orchestrator.dto.PassengerResponse;
import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.CustomerContact;
import com.tamada.travel.orchestrator.model.OrderOperationHistory;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.model.Passenger;
import org.hibernate.Hibernate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;

/**
 * Преобразователь доменных сущностей {@link CompositeOrder} в DTO ответа API.
 */
@Component
public class OrderMapper {

    private final JsonMapper jsonMapper;

    public OrderMapper(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public OrderResponse toResponse(CompositeOrder order) {
        if (order == null) {
            return null;
        }

        List<BookingStepResponse> steps = (order.getBookingSteps() != null && Hibernate.isInitialized(order.getBookingSteps()))
                ? order.getBookingSteps().stream().map(this::toBookingStepResponse).toList()
                : List.of();

        List<PassengerResponse> passengers = (order.getPassengers() != null && Hibernate.isInitialized(order.getPassengers()))
                ? order.getPassengers().stream().map(this::toPassengerResponse).toList()
                : List.of();

        CustomerContactResponse contactResponse = (order.getCustomerContact() != null && Hibernate.isInitialized(order.getCustomerContact()))
                ? toCustomerContactResponse(order.getCustomerContact())
                : null;

        List<OrderOperationHistoryResponse> historyResponses = (order.getOperationHistory() != null && Hibernate.isInitialized(order.getOperationHistory()))
                ? order.getOperationHistory().stream().map(this::toOperationHistoryResponse).toList()
                : List.of();

        BigDecimal proposedBasePrice = null;
        BigDecimal proposedServiceFee = null;
        BigDecimal proposedTotalPrice = null;
        if (order.getStatus() == OrderStatus.AWAITING_USER_CONFIRMATION
                && order.getBookingSteps() != null
                && Hibernate.isInitialized(order.getBookingSteps())) {
            CompositeOrder.PricingSummary proposed = order.calculateProposedPricing();
            proposedBasePrice = proposed.basePrice();
            proposedServiceFee = proposed.serviceFee();
            proposedTotalPrice = proposed.totalPrice();
        }

        return new OrderResponse(
                order.getId(),
                order.getStatus(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                order.getBasePrice(),
                order.getServiceFee(),
                order.getTotalPrice(),
                proposedBasePrice,
                proposedServiceFee,
                proposedTotalPrice,
                steps,
                passengers,
                contactResponse,
                order.getFailureReason(),
                order.getUserMessage(),
                historyResponses
        );
    }

    public BookingStepResponse toBookingStepResponse(BookingStep step) {
        if (step == null) {
            return null;
        }

        Integer roomsCount = null;
        String checkIn = null;
        String checkOut = null;
        List<HotelRoomResponse> roomResponses = null;

        if (step.getType() == BookingType.HOTEL) {
            checkIn = step.getCheckIn();
            checkOut = step.getCheckOut();
            if (step.getRooms() != null
                    && Hibernate.isInitialized(step.getRooms())
                    && !step.getRooms().isEmpty()) {
                roomsCount = step.getRoomsCount();
                roomResponses = step.getRooms().stream()
                        .map(r -> new HotelRoomResponse(
                                r.getId(),
                                r.getRoomId(),
                                r.getVariantId(),
                                r.getCategory(),
                                r.getTariff(),
                                r.getMealType(),
                                r.getPrice(),
                                r.getQuantity(),
                                r.getCancellationPolicy(),
                                r.getStayConditions()
                        ))
                        .toList();
            }
        }

        StepErrorDetailsResponse errorDetails = parseErrorDetails(step.getErrorDetails());

        return new BookingStepResponse(
                step.getId(),
                step.getType(),
                step.getResourceId(),
                step.getStatus(),
                step.getExternalId(),
                step.getPrice(),
                roomsCount,
                checkIn,
                checkOut,
                roomResponses,
                step.getErrorCode(),
                step.getErrorMessage(),
                step.getUserMessage(),
                step.getCancellationReason(),
                errorDetails,
                step.getType() == BookingType.FLIGHT ? step.getDepartureDate() : null,
                step.getType() == BookingType.FLIGHT ? step.getArrivalDate() : null,
                step.getType() == BookingType.INSURANCE ? step.getInsurancePlan() : null,
                step.getType() == BookingType.INSURANCE ? step.getDurationDays() : null,
                step.getProposedPrice(),
                step.getPreviousPrice(),
                step.getFlightDirection(),
                step.getType() == BookingType.TRANSFER ? step.getDestinationAddress() : null,
                step.getType() == BookingType.TRANSFER ? step.getOutboundTime() : null,
                step.getType() == BookingType.TRANSFER ? step.getReturnTime() : null,
                step.getType() == BookingType.TRANSFER ? step.getTransferRouteType() : null
        );
    }

    public OrderOperationHistoryResponse toOperationHistoryResponse(OrderOperationHistory history) {
        if (history == null) {
            return null;
        }

        StepErrorDetailsResponse errorDetails = parseErrorDetails(history.getDetails());

        return new OrderOperationHistoryResponse(
                history.getId(),
                history.getBookingStep() != null ? history.getBookingStep().getId() : null,
                history.getBookingType(),
                history.getOperationType(),
                history.getStatus(),
                history.getHttpStatus(),
                history.getErrorCode(),
                history.getMessage(),
                history.getUserMessage(),
                history.getCancellationReason(),
                errorDetails,
                history.getCreatedAt()
        );
    }

    public PassengerResponse toPassengerResponse(Passenger p) {
        if (p == null) {
            return null;
        }
        return new PassengerResponse(
                p.getId(),
                p.getType(),
                p.getFirstName(),
                p.getLastName(),
                p.getBirthDate(),
                p.getCitizenship(),
                p.getDocumentType(),
                p.getDocumentNumber()
        );
    }

    public CustomerContactResponse toCustomerContactResponse(CustomerContact contact) {
        if (contact == null) {
            return null;
        }
        return new CustomerContactResponse(
                contact.getId(),
                contact.getPhone(),
                contact.getEmail()
        );
    }

    private StepErrorDetailsResponse parseErrorDetails(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(json, StepErrorDetailsResponse.class);
        } catch (JacksonException e) {
            return null;
        }
    }
}
