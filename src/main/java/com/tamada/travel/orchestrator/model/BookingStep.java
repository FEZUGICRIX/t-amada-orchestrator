package com.tamada.travel.orchestrator.model;

import com.tamada.travel.orchestrator.exception.InvalidBookingDataException;
import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.hibernate.annotations.UuidGenerator.Style.VERSION_7;

@Entity
@Table(name = "booking_steps")
@EntityListeners(AuditingEntityListener.class)
@NoArgsConstructor
@Getter
public class BookingStep {

    @Id
    @UuidGenerator(style = VERSION_7)
    private UUID id;

    @Version
    @Column(nullable = false)
    private Long version;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "composite_order_id", nullable = false)
    private CompositeOrder compositeOrder;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingType type;

    @Enumerated(EnumType.STRING)
    @Column(name = "flight_direction", length = 20)
    private FlightDirection flightDirection;

    @Column(name = "resource_id", nullable = false)
    private UUID resourceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BookingStatus status;

    private String externalId;

    @ElementCollection
    @CollectionTable(name = "booking_step_external_ids", joinColumns = @JoinColumn(name = "step_id"))
    @Column(name = "external_id", nullable = false)
    @OrderColumn(name = "position")
    // Hibernate replaces persistent collections with managed wrappers.
    @SuppressWarnings("FieldMayBeFinal")
    private List<String> externalIds = new ArrayList<>();

    public List<String> getExternalIds() {
        return externalIds.isEmpty() && externalId != null ? List.of(externalId) : List.copyOf(externalIds);
    }

    public void retainExternalIds(List<UUID> ids) {
        if (ids == null || ids.isEmpty()) return;
        if (ids.stream().anyMatch(Objects::isNull)) throw new InvalidBookingDataException("External ids must not contain null");
        externalIds.clear();
        ids.stream().map(UUID::toString).distinct().forEach(externalIds::add);
        if (externalId != null && !externalIds.contains(externalId)) externalIds.add(0, externalId);
    }

    @Column(name = "price", nullable = false, precision = 12, scale = 2)
    private BigDecimal price = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "check_in", length = 30)
    private String checkIn;

    @Column(name = "check_out", length = 30)
    private String checkOut;

    @Column(name = "departure_date", length = 30)
    private String departureDate;

    @Column(name = "arrival_date", length = 30)
    private String arrivalDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "insurance_plan", length = 30)
    private InsurancePlan insurancePlan;

    @Column(name = "duration_days")
    private Integer durationDays;

    @Column(name = "destination_address", columnDefinition = "TEXT")
    private String destinationAddress;

    @Column(name = "outbound_time", columnDefinition = "TEXT")
    private String outboundTime;

    @Column(name = "return_time", columnDefinition = "TEXT")
    private String returnTime;

    @Column(name = "transfer_route_type", columnDefinition = "TEXT")
    private String transferRouteType;

    @Column(name = "proposed_price", precision = 12, scale = 2)
    private BigDecimal proposedPrice;

    @Column(name = "previous_price", precision = 12, scale = 2)
    private BigDecimal previousPrice;

    @OneToMany(mappedBy = "bookingStep", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("createdAt ASC, id ASC")
    // JPA persistent fields must remain non-final.
    @SuppressWarnings("FieldMayBeFinal")
    private List<HotelRoom> rooms = new ArrayList<>();

    @Column(name = "error_code")
    private String errorCode;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "user_message", columnDefinition = "TEXT")
    private String userMessage;

    @Column(name = "error_details", columnDefinition = "TEXT")
    private String errorDetails;

    @Column(name = "cancellation_reason", columnDefinition = "TEXT")
    private String cancellationReason;

    @Column(name = "idempotency_epoch", nullable = false)
    private int idempotencyEpoch = 0;

    @CreatedDate
    @Column(nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @LastModifiedDate
    @Column(nullable = false)
    private Instant updatedAt = Instant.now();

    public BookingStep(
            CompositeOrder compositeOrder,
            BookingType type,
            UUID resourceId
    ) {
        this(compositeOrder, type, resourceId, BigDecimal.ZERO);
    }

    public BookingStep(
            CompositeOrder compositeOrder,
            BookingType type,
            UUID resourceId,
            BigDecimal price
    ) {
        if (price != null && price.compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Step price must not be negative");
        }
        this.compositeOrder = compositeOrder;
        this.type = type;
        this.flightDirection = type == BookingType.FLIGHT ? FlightDirection.OUTBOUND : null;
        this.resourceId = resourceId;
        this.price = price != null
                ? price.setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        this.status = BookingStatus.PENDING;
        this.createdAt = Instant.now();
        this.updatedAt = Instant.now();
    }

    public void setStayDates(String checkIn, String checkOut) {
        String normalizedIn = normalizeOptional(checkIn);
        String normalizedOut = normalizeOptional(checkOut);
        if ((normalizedIn != null || normalizedOut != null) && this.type != BookingType.HOTEL) {
            throw new InvalidBookingDataException("Stay dates can only be set for HOTEL booking step");
        }
        this.checkIn = normalizedIn;
        this.checkOut = normalizedOut;
    }

    public void setFlightDirection(FlightDirection flightDirection) {
        if ((type == BookingType.FLIGHT) == (flightDirection == null)) {
            throw new InvalidBookingDataException("Flight direction is required only for FLIGHT booking step");
        }
        this.flightDirection = flightDirection;
    }

    public void setTransferDetails(String destinationAddress, String outboundTime,
                                   String returnTime, String transferRouteType) {
        if (this.type != BookingType.TRANSFER) {
            throw new InvalidBookingDataException("Transfer details are only supported for TRANSFER steps");
        }
        this.destinationAddress = destinationAddress;
        this.outboundTime = outboundTime;
        this.returnTime = returnTime;
        this.transferRouteType = transferRouteType;
    }

    /** Retain the catalog address even when a confirmed hotel disappears from availability search. */
    public void retainHotelAddress(String address) {
        if (type != BookingType.HOTEL || address == null || address.isBlank()) {
            throw new InvalidBookingDataException("A catalog address is required for HOTEL");
        }
        this.destinationAddress = address;
    }

    public void setFlightDates(String departureDate, String arrivalDate) {
        String normalizedDep = normalizeOptional(departureDate);
        String normalizedArr = normalizeOptional(arrivalDate);
        if ((normalizedDep != null || normalizedArr != null) && this.type != BookingType.FLIGHT) {
            throw new InvalidBookingDataException("Flight dates can only be set for FLIGHT booking step");
        }
        this.departureDate = normalizedDep;
        this.arrivalDate = normalizedArr;
    }

    public void setInsuranceDetails(InsurancePlan insurancePlan, Integer durationDays) {
        if ((insurancePlan != null || durationDays != null) && this.type != BookingType.INSURANCE) {
            throw new InvalidBookingDataException("Insurance details can only be set for INSURANCE booking step");
        }
        if (durationDays != null && durationDays < 1) {
            throw new InvalidBookingDataException("Insurance durationDays must be at least 1");
        }
        this.insurancePlan = insurancePlan;
        this.durationDays = durationDays;
    }

    public void updateInsurancePricing(Integer durationDays, BigDecimal price) {
        if (this.type != BookingType.INSURANCE) {
            throw new InvalidBookingDataException("Insurance pricing can only be updated for INSURANCE booking step");
        }
        if (durationDays != null && durationDays < 1) {
            throw new InvalidBookingDataException("Insurance durationDays must be at least 1");
        }
        if (price == null || price.compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Step price must not be negative");
        }
        this.durationDays = durationDays;
        this.price = price.setScale(2, RoundingMode.HALF_UP);
    }

    public void addRoom(String category, String tariff, BigDecimal roomPrice, String stayConditions) {
        addRoom(null, null, category, tariff, null, roomPrice, 1, null, stayConditions);
    }

    public void addRoom(
            String variantId,
            String category,
            String tariff,
            String mealType,
            BigDecimal roomPrice,
            String cancellationPolicy,
            String stayConditions
    ) {
        addRoom(null, variantId, category, tariff, mealType, roomPrice, 1, cancellationPolicy, stayConditions);
    }

    public void addRoom(
            UUID roomId,
            String variantId,
            String category,
            String tariff,
            String mealType,
            BigDecimal roomPrice,
            Integer quantity,
            String cancellationPolicy,
            String stayConditions
    ) {
        if (this.type != BookingType.HOTEL) {
            throw new InvalidBookingDataException("Rooms can only be added to HOTEL booking step");
        }
        HotelRoom room = new HotelRoom(
                this,
                roomId,
                variantId,
                category,
                tariff,
                mealType,
                roomPrice,
                quantity,
                cancellationPolicy,
                stayConditions
        );
        this.rooms.add(room);
    }

    public void recalculatePriceFromRooms() {
        if (rooms != null && !rooms.isEmpty()) {
            this.price = rooms.stream()
                    .filter(room -> room.getPrice() != null)
                    .map(room -> room.getPrice().multiply(
                            BigDecimal.valueOf(room.getQuantity() != null ? room.getQuantity() : 1)))
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .setScale(2, RoundingMode.HALF_UP);
        }
    }

    public int getRoomsCount() {
        if (rooms == null || rooms.isEmpty()) {
            return 0;
        }
        return rooms.stream()
                .mapToInt(room -> room.getQuantity() != null ? room.getQuantity() : 1)
                .sum();
    }

    public void startProcessing() {
        if (status != BookingStatus.PENDING) {
            throw new InvalidStateTransitionException(
                    "Cannot start booking step from status " + status
            );
        }

        this.status = BookingStatus.PROCESSING;
    }

    public void resetToPending() {
        if (status != BookingStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot reset booking step to PENDING from status " + status
            );
        }

        this.status = BookingStatus.PENDING;
    }

    public void confirm(String externalId) {
        if (status != BookingStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot confirm booking step from status " + status
            );
        }

        if (externalId == null || externalId.isBlank()) {
            throw new InvalidBookingDataException(
                    "External booking id must not be empty"
            );
        }

        this.externalId = externalId;
        this.proposedPrice = null;
        this.status = BookingStatus.CONFIRMED;
    }

    /**
     * Переводит шаг в ожидание подтверждения пользователем при изменении цены поставщиком.
     */
    public void awaitPriceConfirmation(String externalId, BigDecimal actualPrice) {
        if (status != BookingStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot await price confirmation from status " + status
            );
        }
        if (actualPrice == null || actualPrice.compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Supplier price must not be null or negative");
        }
        if (externalId != null && !externalId.isBlank()) {
            this.externalId = externalId;
        }
        this.proposedPrice = actualPrice.setScale(2, RoundingMode.HALF_UP);
        this.status = BookingStatus.AWAITING_PRICE_CONFIRMATION;
    }

    /**
     * Подтверждает изменение цены поставщиком по согласию пользователя.
     */
    public void confirmPriceChange() {
        if (status != BookingStatus.AWAITING_PRICE_CONFIRMATION) {
            throw new InvalidStateTransitionException(
                    "Cannot confirm price change from status " + status
            );
        }
        if (proposedPrice == null) {
            throw new InvalidBookingDataException("Proposed price is missing for step " + id);
        }
        this.previousPrice = this.price;
        this.price = this.proposedPrice.setScale(2, RoundingMode.HALF_UP);
        this.proposedPrice = null;
        if (this.externalId != null && !this.externalId.isBlank()) {
            this.status = BookingStatus.CONFIRMED;
        } else {
            this.status = BookingStatus.PENDING;
            this.idempotencyEpoch++;
        }
    }

    public void fail() {
        fail(null, null, null, null);
    }

    public void fail(String errorCode, String errorMessage, String userMessage, String errorDetails) {
        if (status != BookingStatus.PROCESSING) {
            throw new InvalidStateTransitionException(
                    "Cannot fail booking step from status " + status
            );
        }

        this.status = BookingStatus.FAILED;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.userMessage = userMessage;
        this.errorDetails = errorDetails;
    }

    public void startCancelling() {
        startCancelling(null);
    }

    public void startCancelling(String reason) {
        if (status != BookingStatus.CONFIRMED
                && status != BookingStatus.AWAITING_PRICE_CONFIRMATION
                && status != BookingStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot start cancellation from status " + status
            );
        }

        this.status = BookingStatus.CANCELLING;
        if (reason != null && !reason.isBlank()) {
            this.cancellationReason = reason;
        }
    }

    public void cancelPendingOrFailed(String reason, String userMessage) {
        if (status != BookingStatus.PENDING
                && status != BookingStatus.FAILED
                && status != BookingStatus.AWAITING_PRICE_CONFIRMATION) {
            throw new InvalidStateTransitionException(
                    "Cannot directly cancel booking step from status " + status
            );
        }
        this.status = BookingStatus.CANCELLED;
        this.proposedPrice = null;
        updateCancellationInfo(reason, userMessage);
    }

    public boolean isActiveForPricing() {
        return status != BookingStatus.CANCELLED && status != BookingStatus.CANCELLING;
    }

    public BigDecimal effectivePriceForProposedTotal() {
        if (status == BookingStatus.AWAITING_PRICE_CONFIRMATION && proposedPrice != null) {
            return proposedPrice;
        }
        return price != null ? price : BigDecimal.ZERO;
    }

    public void cancel() {
        cancel(null, null);
    }

    public void cancel(String reason, String userMessage) {
        if (status != BookingStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot cancel booking step from status " + status
            );
        }

        this.status = BookingStatus.CANCELLED;
        updateCancellationInfo(reason, userMessage);
    }

    public void markSkipped(String reason, String userMessage) {
        updateCancellationInfo(reason, userMessage);
    }

    private void updateCancellationInfo(String reason, String userMessage) {
        if (reason != null && !reason.isBlank()) {
            this.cancellationReason = reason;
        }
        if (userMessage != null && !userMessage.isBlank()) {
            this.userMessage = userMessage;
        }
    }

    public void clearSkipInfo() {
        this.cancellationReason = null;
        this.userMessage = null;
    }

    public void replace(UUID newResourceId, BigDecimal newPrice) {
        replace(newResourceId, newPrice, null, null);
    }

    public void replace(UUID newResourceId, BigDecimal newPrice, String checkIn, String checkOut) {
        if (status == BookingStatus.CONFIRMED
                || status == BookingStatus.AWAITING_PRICE_CONFIRMATION
                || status == BookingStatus.PROCESSING
                || status == BookingStatus.CANCELLING) {
            throw new InvalidStateTransitionException(
                    "Cannot replace booking step in status " + status + " without compensating it first");
        }
        if (newResourceId == null) {
            throw new InvalidBookingDataException("Resource id must not be null");
        }
        if (newPrice != null && newPrice.compareTo(BigDecimal.ZERO) < 0) {
            throw new InvalidBookingDataException("Step price must not be negative");
        }
        this.resourceId = newResourceId;
        if (type == BookingType.HOTEL) this.destinationAddress = null;
        this.idempotencyEpoch++;
        this.price = newPrice != null
                ? newPrice.setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        this.status = BookingStatus.PENDING;
        this.externalId = null;
        this.externalIds.clear();
        this.proposedPrice = null;
        this.previousPrice = null;
        this.errorCode = null;
        this.errorMessage = null;
        this.userMessage = null;
        this.errorDetails = null;
        this.cancellationReason = null;
        this.rooms.clear();
        this.departureDate = null;
        this.arrivalDate = null;
        this.insurancePlan = null;
        this.durationDays = null;
        setStayDates(checkIn != null ? checkIn : this.checkIn, checkOut != null ? checkOut : this.checkOut);
    }

    private static String normalizeOptional(String value) {
        return value != null && !value.isBlank() ? value.trim() : null;
    }
}
