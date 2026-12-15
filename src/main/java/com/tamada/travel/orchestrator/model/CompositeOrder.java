package com.tamada.travel.orchestrator.model;

import com.tamada.travel.orchestrator.dto.HotelRoomRequest;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import jakarta.persistence.*;
import lombok.Getter;
import org.hibernate.annotations.UuidGenerator;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static org.hibernate.annotations.UuidGenerator.Style.VERSION_7;

@Entity
@Table(name = "composite_orders")
@EntityListeners(AuditingEntityListener.class)
@Getter
public class CompositeOrder {

    @Id
    @UuidGenerator(style = VERSION_7)
    private UUID id;

    @Version
    @Column(nullable = false)
    private Long version;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @CreatedDate
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(nullable = false)
    private Instant updatedAt;

    @OneToMany(mappedBy = "compositeOrder", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("createdAt ASC, id ASC")
    private List<BookingStep> bookingSteps = new ArrayList<>();

    @OneToMany(mappedBy = "compositeOrder", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("createdAt ASC, id ASC")
    private List<Passenger> passengers = new ArrayList<>();

    @OneToOne(mappedBy = "compositeOrder", cascade = CascadeType.ALL, orphanRemoval = true)
    private CustomerContact customerContact;

    @OneToMany(mappedBy = "compositeOrder", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("createdAt ASC, id ASC")
    private List<OrderOperationHistory> operationHistory = new ArrayList<>();

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    @Column(name = "user_message", columnDefinition = "TEXT")
    private String userMessage;

    public static final BigDecimal SERVICE_FEE_RATE = new BigDecimal("0.0067");

    @Column(name = "base_price", nullable = false, precision = 12, scale = 2)
    private BigDecimal basePrice = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "service_fee", nullable = false, precision = 12, scale = 2)
    private BigDecimal serviceFee = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "total_price", nullable = false, precision = 12, scale = 2)
    private BigDecimal totalPrice = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    protected CompositeOrder() {
        this.createdAt = Instant.now();
        this.updatedAt = Instant.now();
    }

    public static CompositeOrder create() {
        CompositeOrder order = new CompositeOrder();
        order.status = OrderStatus.NEW;
        order.basePrice = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        order.serviceFee = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        order.totalPrice = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return order;
    }

    public BookingStep addBookingStep(BookingType type, UUID resourceId) {
        return addBookingStep(type, resourceId, BigDecimal.ZERO);
    }

    public BookingStep addBookingStep(BookingType type, UUID resourceId, BigDecimal price) {
        BookingStep bookingStep = new BookingStep(this, type, resourceId, price);
        bookingSteps.add(bookingStep);
        recalculatePricing();
        return bookingStep;
    }

    public void recalculatePricing() {
        PricingSummary pricing = calculatePricing(BookingStep::getPrice);
        this.basePrice = pricing.basePrice();
        this.serviceFee = pricing.serviceFee();
        this.totalPrice = pricing.totalPrice();
    }

    public PricingSummary calculateProposedPricing() {
        return calculatePricing(BookingStep::effectivePriceForProposedTotal);
    }

    private PricingSummary calculatePricing(Function<BookingStep, BigDecimal> stepPrice) {
        if (status == OrderStatus.CANCELLED) {
            BigDecimal zero = BigDecimal.ZERO.setScale(2);
            return new PricingSummary(zero, zero, zero);
        }
        BigDecimal base = bookingSteps.stream()
                .filter(BookingStep::isActiveForPricing)
                .map(stepPrice)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal fee = base
                .multiply(SERVICE_FEE_RATE)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = base
                .add(fee)
                .setScale(2, RoundingMode.HALF_UP);
        return new PricingSummary(base, fee, total);
    }

    public record PricingSummary(BigDecimal basePrice, BigDecimal serviceFee, BigDecimal totalPrice) {
    }

    public void addPassenger(
            PassengerType type,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String citizenship,
            String documentType,
            String documentNumber
    ) {
        Passenger passenger = new Passenger(
                this,
                type,
                firstName,
                lastName,
                birthDate,
                citizenship,
                documentType,
                documentNumber
        );
        passengers.add(passenger);
    }

    /**
     * Рассчитывает количество требуемых физических мест для группы пассажиров,
     * исключая младенцев без места (INFANT).
     */
    public int calculateSeatsCount() {
        if (passengers == null || passengers.isEmpty()) {
            return 0;
        }
        return (int) passengers.stream()
                .filter(p -> p.getType() != PassengerType.INFANT)
                .count();
    }

    /**
     * Подсчитывает количество пассажиров указанной категории.
     */
    public int countPassengersByType(PassengerType type) {
        if (passengers == null || passengers.isEmpty()) {
            return 0;
        }
        return (int) passengers.stream()
                .filter(p -> p.getType() == type)
                .count();
    }

    public void setCustomerContact(String phone, String email) {
        if (phone == null && email == null) {
            this.customerContact = null;
        } else {
            this.customerContact = new CustomerContact(this, phone, email);
        }
    }

    public OrderOperationHistory recordOperation(
            BookingStep step,
            BookingType type,
            String operationType,
            String status,
            Integer httpStatus,
            String errorCode,
            String message,
            String userMessage,
            String details,
            String cancellationReason
    ) {
        OrderOperationHistory history = new OrderOperationHistory(
                this,
                step,
                type,
                operationType,
                status,
                httpStatus,
                errorCode,
                message,
                userMessage,
                details,
                cancellationReason
        );
        this.operationHistory.add(history);
        return history;
    }

    public boolean hasStepsAwaitingPriceConfirmation() {
        return bookingSteps.stream()
                .anyMatch(step -> step.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION);
    }

    public void startProcessing() {
        if (status == OrderStatus.COMPLETED) {
            boolean hasPendingSteps = bookingSteps.stream()
                    .anyMatch(step -> step.getStatus() == BookingStatus.PENDING);
            if (!hasPendingSteps) {
                throw new InvalidStateTransitionException(
                        "Cannot start order processing from status COMPLETED: no pending steps to book");
            }
        } else if (status == OrderStatus.AWAITING_USER_CONFIRMATION) {
            if (hasStepsAwaitingPriceConfirmation()) {
                throw new InvalidStateTransitionException(
                        "Cannot start order processing while price changes are awaiting user confirmation");
            }
        } else if (status != OrderStatus.NEW && status != OrderStatus.FAILED) {
            throw new InvalidStateTransitionException(
                    "Cannot start order processing from status " + status);
        }

        this.status = OrderStatus.PROCESSING;
    }

    public void awaitUserConfirmation(String reason, String userMessage) {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot move order to AWAITING_USER_CONFIRMATION from status " + status);
        }
        if (!hasStepsAwaitingPriceConfirmation()) {
            throw new InvalidStateTransitionException(
                    "Cannot move order to AWAITING_USER_CONFIRMATION without steps awaiting price confirmation");
        }
        this.status = OrderStatus.AWAITING_USER_CONFIRMATION;
        if (reason != null && !reason.isBlank()) {
            this.failureReason = reason;
        }
        if (userMessage != null && !userMessage.isBlank()) {
            this.userMessage = userMessage;
        }
    }

    public void confirmPriceChanges() {
        if (status != OrderStatus.AWAITING_USER_CONFIRMATION) {
            throw new InvalidStateTransitionException(
                    "Cannot confirm price changes from status " + status);
        }
        if (!hasStepsAwaitingPriceConfirmation()) {
            throw new InvalidStateTransitionException(
                    "No booking steps are awaiting price confirmation");
        }
        for (BookingStep step : bookingSteps) {
            if (step.getStatus() == BookingStatus.AWAITING_PRICE_CONFIRMATION) {
                step.confirmPriceChange();
            }
        }
        recalculatePricing();
        this.failureReason = null;
        this.userMessage = null;
    }

    public void refreshStatusAfterStepResolution() {
        if (status != OrderStatus.AWAITING_USER_CONFIRMATION || hasStepsAwaitingPriceConfirmation()) {
            return;
        }
        boolean hasFailed = bookingSteps.stream()
                .anyMatch(s -> s.getStatus() == BookingStatus.FAILED);
        boolean hasPending = bookingSteps.stream()
                .anyMatch(s -> s.getStatus() == BookingStatus.PENDING);
        boolean hasConfirmed = bookingSteps.stream()
                .anyMatch(s -> s.getStatus() == BookingStatus.CONFIRMED);
        if (hasFailed) {
            this.status = OrderStatus.FAILED;
        } else if (hasPending) {
            this.status = hasConfirmed ? OrderStatus.FAILED : OrderStatus.NEW;
            this.failureReason = null;
            this.userMessage = null;
        } else if (hasConfirmed) {
            this.status = OrderStatus.COMPLETED;
            this.failureReason = null;
            this.userMessage = null;
        }
    }

    public void complete() {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot complete order from status " + status);
        }

        boolean allActiveStepsConfirmed = bookingSteps.stream()
                .filter(BookingStep::isActiveForPricing)
                .allMatch(step -> step.getStatus() == BookingStatus.CONFIRMED);

        if (!allActiveStepsConfirmed) {
            throw new InvalidStateTransitionException(
                    "Cannot complete order while booking steps are not confirmed");
        }

        this.status = OrderStatus.COMPLETED;
    }

    public void fail() {
        fail(null, null);
    }

    public void fail(String failureReason, String userMessage) {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot fail order from status " + status);
        }

        this.status = OrderStatus.FAILED;
        if (failureReason != null && !failureReason.isBlank()) {
            this.failureReason = failureReason;
        }
        if (userMessage != null && !userMessage.isBlank()) {
            this.userMessage = userMessage;
        }
    }

    public void failCurrentBookingStep() {
        failCurrentBookingStep(null, null, null, null);
    }

    public void failCurrentBookingStep(String errorCode, String errorMessage, String userMessage, String errorDetails) {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot fail booking step when order is in status " + status);
        }

        BookingStep currentStep = bookingSteps.stream()
                .filter(step -> step.getStatus() == BookingStatus.PROCESSING)
                .findFirst()
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "Cannot fail booking step because no step is processing"));

        failStepInternal(currentStep, errorCode, errorMessage, userMessage, errorDetails);
    }

    public void failBookingStep(
            UUID stepId,
            String errorCode,
            String errorMessage,
            String userMessage,
            String errorDetails
    ) {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot fail booking step when order is in status " + status);
        }

        BookingStep targetStep = findBookingStep(stepId)
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "Booking step not found: " + stepId));

        failStepInternal(targetStep, errorCode, errorMessage, userMessage, errorDetails);
    }

    private void failStepInternal(
            BookingStep targetStep,
            String errorCode,
            String errorMessage,
            String userMessage,
            String errorDetails
    ) {
        targetStep.fail(errorCode, errorMessage, userMessage, errorDetails);
        fail(errorMessage, userMessage);
    }

    public void resetStepToPending(UUID stepId) {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot reset step for order in status " + status);
        }
        findBookingStep(stepId)
                .filter(step -> step.getStatus() == BookingStatus.PROCESSING)
                .ifPresent(BookingStep::resetToPending);
    }

    public void startCancelling() {
        if (status != OrderStatus.NEW
                && status != OrderStatus.FAILED
                && status != OrderStatus.PROCESSING
                && status != OrderStatus.AWAITING_USER_CONFIRMATION
                && status != OrderStatus.COMPLETED
                && status != OrderStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot start order cancellation from status " + status);
        }

        this.status = OrderStatus.CANCELLING;
    }

    public void cancel() {
        cancel(null, null);
    }

    public void cancel(String reason, String userMessage) {
        if (status != OrderStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot cancel order from status " + status);
        }

        this.status = OrderStatus.CANCELLED;
        if (reason != null && !reason.isBlank()) {
            this.failureReason = reason;
        }
        if (userMessage != null && !userMessage.isBlank()) {
            this.userMessage = userMessage;
        }
    }

    public void resetProcessingStepsToPending() {
        if (status != OrderStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot reset steps for order in status " + status);
        }

        for (BookingStep step : bookingSteps) {
            if (step.getStatus() == BookingStatus.PROCESSING) {
                step.resetToPending();
            }
        }
    }

    public Optional<BookingStep> findBookingStep(UUID stepId) {
        if (stepId == null) {
            return Optional.empty();
        }
        return bookingSteps.stream()
                .filter(step -> Objects.equals(step.getId(), stepId))
                .findFirst();
    }

    public Optional<BookingStep> findHotelStep() {
        return bookingSteps.stream()
                .filter(step -> step.getType() == BookingType.HOTEL)
                .findFirst();
    }

    public void clearPendingStepsSkipInfo() {
        for (BookingStep step : bookingSteps) {
            if (step.getStatus() == BookingStatus.PENDING) {
                step.clearSkipInfo();
            }
        }
    }

    public BookingStep replaceBookingStep(
            UUID stepId,
            UUID newResourceId,
            BigDecimal newPrice,
            List<HotelRoomRequest> rooms
    ) {
        return replaceBookingStep(stepId, newResourceId, newPrice, null, null, rooms);
    }

    public BookingStep replaceBookingStep(
            UUID stepId,
            UUID newResourceId,
            BigDecimal newPrice,
            String checkIn,
            String checkOut,
            List<HotelRoomRequest> rooms
    ) {
        if (status == OrderStatus.PROCESSING
                || status == OrderStatus.CANCELLED
                || status == OrderStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot modify order in status " + status);
        }

        BookingStep step = findBookingStep(stepId)
                .orElseThrow(() -> new InvalidStateTransitionException(
                        "Booking step not found: " + stepId));

        step.replace(newResourceId, newPrice, checkIn, checkOut);
        if (step.getType() == BookingType.HOTEL && rooms != null && !rooms.isEmpty()) {
            for (var roomReq : rooms) {
                step.addRoom(
                        roomReq.roomId(),
                        roomReq.variantId(),
                        roomReq.effectiveCategory(),
                        roomReq.effectiveTariff(),
                        roomReq.mealType(),
                        roomReq.price(),
                        roomReq.effectiveQuantity(),
                        roomReq.cancellationPolicy(),
                        roomReq.stayConditions()
                );
            }
            step.recalculatePriceFromRooms();
        }
        recalculatePricing();

        if (status == OrderStatus.FAILED) {
            this.failureReason = null;
            this.userMessage = null;
        }

        return step;
    }

    public Optional<BookingStep> startNextBookingStep() {
        if (status != OrderStatus.PROCESSING) {
            return Optional.empty();
        }

        boolean hasProcessingStep = bookingSteps.stream()
                .anyMatch(step -> step.getStatus() == BookingStatus.PROCESSING);

        if (hasProcessingStep) {
            return Optional.empty();
        }

        return bookingSteps.stream()
                .filter(step -> step.getStatus() == BookingStatus.PENDING)
                .sorted(java.util.Comparator.comparing(step -> step.getType() == BookingType.TRANSFER))
                .findFirst()
                .map(step -> {
                    step.startProcessing();
                    return step;
                });
    }
}
