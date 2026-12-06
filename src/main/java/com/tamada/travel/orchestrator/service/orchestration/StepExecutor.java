package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.client.BookingClientRegistry;
import com.tamada.travel.orchestrator.client.OutgoingIdempotencyKeys;
import com.tamada.travel.orchestrator.client.dto.BookingRequest;
import com.tamada.travel.orchestrator.client.dto.BookingResponse;
import com.tamada.travel.orchestrator.exception.ExternalBookingException;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import com.tamada.travel.orchestrator.exception.OrderNotFoundException;
import com.tamada.travel.orchestrator.model.BookingStep;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.repository.CompositeOrderRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.BiConsumer;

/**
 * Исполнитель отдельного шага бронирования (forward transaction).
 * Отвечает за вызов внешнего сервиса, валидацию ответа, запись длительности вызова и фиксацию статуса шага в БД.
 */
@Component
@Slf4j
public class StepExecutor {

    private final BookingClientRegistry clientRegistry;
    private final StepResponseValidator responseValidator;
    private final CompositeOrderRepository repository;
    private final TransactionTemplate transactionTemplate;
    private final SagaMetrics metrics;

    public StepExecutor(
            BookingClientRegistry clientRegistry,
            StepResponseValidator responseValidator,
            CompositeOrderRepository repository,
            TransactionTemplate transactionTemplate
    ) {
        this(clientRegistry, responseValidator, repository, transactionTemplate, null);
    }

    @Autowired
    public StepExecutor(
            BookingClientRegistry clientRegistry,
            StepResponseValidator responseValidator,
            CompositeOrderRepository repository,
            TransactionTemplate transactionTemplate,
            SagaMetrics metrics
    ) {
        this.clientRegistry = clientRegistry;
        this.responseValidator = responseValidator;
        this.repository = repository;
        this.transactionTemplate = transactionTemplate;
        this.metrics = metrics;
    }

    public StepExecutionResult executeStep(
            UUID orderId,
            UUID bookingReference,
            BookingType type,
            UUID resourceId
    ) {
        return executeStep(orderId, bookingReference, type, resourceId, (order, step) -> { });
    }

    /** Runs the confirmation handler inside the transaction that confirms the step. */
    public StepExecutionResult executeStep(
            UUID orderId,
            UUID bookingReference,
            BookingType type,
            UUID resourceId,
            BiConsumer<CompositeOrder, BookingStep> confirmationHandler
    ) {
        Objects.requireNonNull(confirmationHandler, "confirmationHandler");
        long startNanos = System.nanoTime();
        boolean callSucceeded = false;
        try {
            BookingInvocation invocation = prepareBookingInvocation(orderId, bookingReference, resourceId);
            BookingRequest request = invocation.request();
            BookingResponse response = clientRegistry.book(type, request, invocation.idempotencyKey());

            responseValidator.validateBookingResponse(bookingReference, response);
            callSucceeded = true;

            BigDecimal expectedPrice = request.price() != null ? request.price() : BigDecimal.ZERO;
            BigDecimal actualPrice = response.price();
            boolean explicitPriceChanged = "PRICE_CHANGED".equalsIgnoreCase(response.status())
                    || Boolean.TRUE.equals(response.priceChanged());
            boolean priceDiffers = actualPrice != null && actualPrice.compareTo(expectedPrice) != 0;

            if (explicitPriceChanged || priceDiffers) {
                BigDecimal resolvedNewPrice = actualPrice != null ? actualPrice : expectedPrice;
                inTransaction(() -> {
                    BookingStep step = findBookingStep(orderId, bookingReference);
                    String externalId = response.id() != null ? response.id().toString() : null;
                    step.awaitPriceConfirmation(externalId, resolvedNewPrice);
                    step.retainExternalIds(response.externalIds());
                    return true;
                });
                return new StepExecutionResult.PriceChanged(response.id(), expectedPrice, resolvedNewPrice);
            }

            inTransaction(() -> {
                CompositeOrder order = findOrder(orderId);
                BookingStep step = order.findBookingStep(bookingReference)
                        .orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + bookingReference));
                step.confirm(response.id().toString());
                step.retainExternalIds(response.externalIds());
                try {
                    confirmationHandler.accept(order, step);
                } catch (RuntimeException exception) {
                    throw new ConfirmationHistoryException(exception);
                }
                return true;
            });

            return new StepExecutionResult.Success(response.id());
        } catch (ConfirmationHistoryException exception) {
            // The supplier already booked the resource. Leave the saga recoverable with
            // the same idempotency key rather than treating an audit failure as a booking rejection.
            throw (RuntimeException) exception.getCause();
        } catch (ExternalBookingException exception) {
            log.warn(
                    "External booking failed: orderId={}, bookingStepId={}, "
                            + "bookingType={}, httpStatus={}, message={}",
                    orderId,
                    bookingReference,
                    type,
                    exception.getHttpStatus().value(),
                    exception.getMessage()
            );
            return new StepExecutionResult.Failure(exception);
        } catch (RuntimeException exception) {
            log.warn(
                    "Booking step execution failed: orderId={}, bookingStepId={}, "
                            + "bookingType={}, message={}",
                    orderId,
                    bookingReference,
                    type,
                    exception.getMessage()
            );
            return new StepExecutionResult.Failure(exception);
        } finally {
            if (metrics != null) {
                metrics.recordBookingClientDuration(
                        type,
                        "book",
                        callSucceeded,
                        Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos))
                );
            }
        }
    }

    private BookingInvocation prepareBookingInvocation(UUID orderId, UUID bookingReference, UUID resourceId) {
        return inTransaction(() -> {
            CompositeOrder order = findOrder(orderId);
            BookingStep step = order.findBookingStep(bookingReference).orElseThrow(() -> new InvalidStateTransitionException("Booking step not found: " + bookingReference));
            if (step.getType() == BookingType.TRANSFER) {
                var hotel = com.tamada.travel.orchestrator.service.TransferDetailsService.requireHotel(order);
                if (hotel.getStatus() != com.tamada.travel.orchestrator.model.BookingStatus.CONFIRMED) {
                    throw new InvalidStateTransitionException("TRANSFER requires a confirmed HOTEL before supplier dispatch");
                }
                com.tamada.travel.orchestrator.service.TransferDetailsService.validateTimes(
                        step.getOutboundTime(), step.getReturnTime(), step.getTransferRouteType());
                if (step.getDestinationAddress() == null || step.getDestinationAddress().isBlank()) {
                    throw new InvalidStateTransitionException("TRANSFER requires the selected hotel address");
                }
            }
            int idempotencyEpoch = step.getIdempotencyEpoch();
            BigDecimal price = (step.getPrice() != null && step.getPrice().compareTo(BigDecimal.ZERO) > 0)
                    ? step.getPrice()
                    : null;

            List<BookingRequest.RoomDetail> rooms = (step.getRooms() != null && !step.getRooms().isEmpty())
                    ? step.getRooms().stream()
                    .map(r -> new BookingRequest.RoomDetail(
                            r.getId(),
                            r.getRoomId(),
                            r.getVariantId(),
                            r.getCategory(),
                            r.getTariff(),
                            r.getMealType(),
                            r.getPrice(),
                            r.getQuantity(),
                            r.getCancellationPolicy(),
                            r.getStayConditions()))
                    .toList()
                    : null;

            String checkIn = (step.getType() == BookingType.HOTEL) ? step.getCheckIn() : null;
            String checkOut = (step.getType() == BookingType.HOTEL) ? step.getCheckOut() : null;
            String departureDate = (step.getType() == BookingType.FLIGHT) ? step.getDepartureDate() : null;
            String arrivalDate = (step.getType() == BookingType.FLIGHT) ? step.getArrivalDate() : null;
            String insurancePlan = (step.getType() == BookingType.INSURANCE && step.getInsurancePlan() != null)
                    ? step.getInsurancePlan().name()
                    : null;
            Integer durationDays = (step.getType() == BookingType.INSURANCE) ? step.getDurationDays() : null;

            boolean hasPassengers = order.getPassengers() != null && !order.getPassengers().isEmpty();
            Integer seatsCount = hasPassengers ? order.calculateSeatsCount() : null;
            Integer adultsCount = hasPassengers ? order.countPassengersByType(PassengerType.ADULT) : null;
            Integer childrenCount = hasPassengers ? order.countPassengersByType(PassengerType.CHILD) : null;
            Integer infantsCount = hasPassengers ? order.countPassengersByType(PassengerType.INFANT) : null;

            BookingRequest.CustomerContactDetail contact = (order.getCustomerContact() != null)
                    ? new BookingRequest.CustomerContactDetail(order.getCustomerContact().getPhone(), order.getCustomerContact().getEmail())
                    : null;

            BookingRequest request = new BookingRequest(
                    resourceId,
                    bookingReference,
                    price,
                    "RUB",
                    seatsCount,
                    adultsCount,
                    childrenCount,
                    infantsCount,
                    checkIn,
                    checkOut,
                    departureDate,
                    arrivalDate,
                    insurancePlan,
                    durationDays,
                    rooms,
                    contact,
                    step.getDestinationAddress(),
                    step.getOutboundTime(),
                    step.getReturnTime(),
                    step.getTransferRouteType()
            );
            String idempotencyKey = OutgoingIdempotencyKeys.forBooking(bookingReference, resourceId, idempotencyEpoch);
            return new BookingInvocation(request, idempotencyKey);
        });
    }

    private record BookingInvocation(BookingRequest request, String idempotencyKey) {
    }

    private static final class ConfirmationHistoryException extends RuntimeException {
        private ConfirmationHistoryException(RuntimeException cause) {
            super(cause);
        }
    }

    private BookingStep findBookingStep(UUID orderId, UUID stepId) {
        return findOrder(orderId).getBookingSteps().stream()
                .filter(candidate -> Objects.equals(candidate.getId(), stepId))
                .findFirst()
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "Booking step not found: " + stepId
                ));
    }

    private CompositeOrder findOrder(UUID orderId) {
        return repository.findById(orderId)
                .orElseThrow(() -> new OrderNotFoundException(orderId));
    }

    private <T> T inTransaction(Supplier<T> action) {
        return Objects.requireNonNull(
                transactionTemplate.execute(status -> action.get())
        );
    }
}
