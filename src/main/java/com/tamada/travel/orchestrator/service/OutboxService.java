package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.dto.outbox.OrderCreatedOutboxPayload;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OutboxMessage;
import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.model.Passenger;
import com.tamada.travel.orchestrator.model.PassengerType;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import io.micrometer.core.instrument.Gauge;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@Slf4j
public class OutboxService {

    public static final String AGGREGATE_TYPE_COMPOSITE_ORDER = "COMPOSITE_ORDER";
    public static final String EVENT_ORDER_CREATED = "ORDER_CREATED";
    public static final String EVENT_ORDER_PROCESSING = "ORDER_PROCESSING";
    public static final String EVENT_ORDER_AWAITING_USER_CONFIRMATION = "ORDER_AWAITING_USER_CONFIRMATION";
    public static final String EVENT_ORDER_COMPLETED = "ORDER_COMPLETED";
    public static final String EVENT_ORDER_CANCELLED = "ORDER_CANCELLED";
    public static final String EVENT_ORDER_FAILED = "ORDER_FAILED";

    private final OutboxRepository outboxRepository;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;
    private final SagaMetrics metrics;
    private final Clock clock;

    public OutboxService(
            OutboxRepository outboxRepository,
            JsonMapper jsonMapper
    ) {
        this(outboxRepository, jsonMapper, null, null, Clock.systemUTC());
    }

    @Autowired
    public OutboxService(
            OutboxRepository outboxRepository,
            JsonMapper jsonMapper,
            @Nullable TransactionTemplate transactionTemplate,
            @Nullable SagaMetrics metrics,
            @Nullable Clock clock
    ) {
        this.outboxRepository = outboxRepository;
        this.jsonMapper = jsonMapper;
        this.transactionTemplate = transactionTemplate;
        this.metrics = metrics;
        this.clock = clock != null ? clock : Clock.systemUTC();

        registerBacklogMetric();
    }

    private void registerBacklogMetric() {
        if (metrics != null && metrics.getRegistry() != null) {
            Gauge.builder("orchestrator.outbox.pending.backlog", this,
                            OutboxService::countPendingMessages)
                    .description("Current number of pending outbox messages waiting to be published to Kafka")
                    .register(metrics.getRegistry());
        }
    }

    @Transactional(readOnly = true)
    public long countPendingMessages() {
        return outboxRepository.countByStatus(OutboxStatus.PENDING);
    }

    @Transactional(readOnly = true)
    public Slice<OutboxMessage> fetchPendingBatch(int batchSize) {
        Pageable pageable = PageRequest.of(0, batchSize);
        Slice<OutboxMessage> slice = outboxRepository.findReadyPendingMessages(Instant.now(clock), pageable);
        return slice != null ? slice : new SliceImpl<>(List.of(), pageable, false);
    }

    @Transactional
    public void saveMessageStatus(OutboxMessage message) {
        if (message != null) {
            saveMessageStatuses(List.of(message));
        }
    }

    @Transactional
    public void saveMessageStatuses(List<OutboxMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> doSaveMessageStatuses(messages));
            return;
        }
        doSaveMessageStatuses(messages);
    }

    private void doSaveMessageStatuses(List<OutboxMessage> messages) {
        Map<OutboxStatus, List<UUID>> terminalIdsByStatus = new EnumMap<>(OutboxStatus.class);
        Map<OutboxStatus, Instant> processedAtByStatus = new EnumMap<>(OutboxStatus.class);
        List<OutboxMessage> individualSaves = new ArrayList<>();

        for (OutboxMessage message : messages) {
            if (message.getId() == null) {
                individualSaves.add(message);
                continue;
            }
            if (message.getStatus() == OutboxStatus.SENT) {
                terminalIdsByStatus.computeIfAbsent(OutboxStatus.SENT, ignored -> new ArrayList<>())
                        .add(message.getId());
                if (message.getProcessedAt() != null) {
                    processedAtByStatus.putIfAbsent(OutboxStatus.SENT, message.getProcessedAt());
                }
            } else {
                // Retry schedules (PENDING with retryCount/nextRetryAt/lastError), FAILED, DEAD_LETTER
                // persist full error/retry metadata via saveAll
                individualSaves.add(message);
            }
        }

        for (Map.Entry<OutboxStatus, List<UUID>> entry : terminalIdsByStatus.entrySet()) {
            OutboxStatus status = entry.getKey();
            Instant processedAt = processedAtByStatus.getOrDefault(status, Instant.now(clock));
            outboxRepository.updateStatusByIds(entry.getValue(), status, processedAt);
        }

        if (!individualSaves.isEmpty()) {
            outboxRepository.saveAll(individualSaves);
        }
    }

    @Transactional
    public OutboxMessage saveOrderCreatedEvent(CompositeOrder order) {
        return saveOrderLifecycleEvent(order, EVENT_ORDER_CREATED);
    }

    @Transactional
    public OutboxMessage saveOrderProcessingEvent(CompositeOrder order) {
        return saveOrderLifecycleEvent(order, EVENT_ORDER_PROCESSING);
    }

    @Transactional
    public OutboxMessage saveOrderAwaitingConfirmationEvent(CompositeOrder order) {
        return saveOrderLifecycleEvent(order, EVENT_ORDER_AWAITING_USER_CONFIRMATION);
    }

    @Transactional
    public OutboxMessage saveOrderCompletedEvent(CompositeOrder order) {
        return saveOrderLifecycleEvent(order, EVENT_ORDER_COMPLETED);
    }

    @Transactional
    public OutboxMessage saveOrderCancelledEvent(CompositeOrder order) {
        return saveOrderLifecycleEvent(order, EVENT_ORDER_CANCELLED);
    }

    @Transactional
    public OutboxMessage saveOrderFailedEvent(CompositeOrder order) {
        return saveOrderLifecycleEvent(order, EVENT_ORDER_FAILED);
    }

    @Transactional
    public OutboxMessage saveOrderLifecycleEvent(CompositeOrder order, String eventType) {
        OrderCreatedOutboxPayload payload = buildPayload(order);
        String jsonPayload;
        try {
            jsonPayload = jsonMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            log.error("Failed to serialize outbox payload for order {}, event {}", order.getId(), eventType, e);
            throw new IllegalStateException("Could not serialize outbox payload", e);
        }

        OutboxMessage message = new OutboxMessage(
                AGGREGATE_TYPE_COMPOSITE_ORDER,
                order.getId().toString(),
                eventType,
                jsonPayload
        );

        OutboxMessage saved = outboxRepository.save(message);
        log.info("Saved outbox message id={} event={} for order={}", saved.getId(), eventType, order.getId());
        return saved;
    }

    private OrderCreatedOutboxPayload buildPayload(CompositeOrder order) {
        List<Passenger> passengers;
        try {
            passengers = (order.getPassengers() != null && org.hibernate.Hibernate.isInitialized(order.getPassengers()))
                    ? order.getPassengers()
                    : List.of();
        } catch (Exception e) {
            passengers = List.of();
        }

        int adultsCount = (int) passengers.stream()
                .filter(p -> p.getType() == PassengerType.ADULT)
                .count();
        int childrenCount = (int) passengers.stream()
                .filter(p -> p.getType() == PassengerType.CHILD)
                .count();
        int infantsCount = (int) passengers.stream()
                .filter(p -> p.getType() == PassengerType.INFANT)
                .count();

        var passengerPayloads = passengers.stream()
                .map(p -> {
                    String maskedDoc = OrderCreatedOutboxPayload.PassengerPayload.maskDocument(p.getDocumentNumber());
                    return new OrderCreatedOutboxPayload.PassengerPayload(
                            p.getId(),
                            p.getType(),
                            p.getFirstName(),
                            p.getLastName(),
                            p.getBirthDate(),
                            p.getCitizenship(),
                            p.getDocumentType(),
                            maskedDoc,
                            maskedDoc
                    );
                })
                .toList();

        var groupComposition = new OrderCreatedOutboxPayload.GroupCompositionPayload(
                passengers.size(),
                adultsCount,
                childrenCount,
                infantsCount,
                passengerPayloads
        );

        OrderCreatedOutboxPayload.CustomerContactPayload contactPayload = null;
        try {
            if (order.getCustomerContact() != null && org.hibernate.Hibernate.isInitialized(order.getCustomerContact())) {
                contactPayload = new OrderCreatedOutboxPayload.CustomerContactPayload(
                        order.getCustomerContact().getPhone(),
                        order.getCustomerContact().getEmail()
                );
            }
        } catch (Exception e) {
            log.debug("CustomerContact not initialized for outbox order {}: {}", order.getId(), e.getMessage());
        }

        var steps = order.getBookingSteps() != null ? order.getBookingSteps() : List.<com.tamada.travel.orchestrator.model.BookingStep>of();
        var selectedOptions = steps.stream()
                .map(step -> {
                    Integer roomsCount = null;
                    String checkIn = null;
                    String checkOut = null;
                    List<OrderCreatedOutboxPayload.HotelRoomPayload> roomPayloads = null;
                    if (step.getType() == com.tamada.travel.orchestrator.model.BookingType.HOTEL) {
                        checkIn = step.getCheckIn();
                        checkOut = step.getCheckOut();
                        try {
                            if (step.getRooms() != null && !step.getRooms().isEmpty()) {
                                roomsCount = step.getRoomsCount();
                                roomPayloads = step.getRooms().stream()
                                        .map(r -> new OrderCreatedOutboxPayload.HotelRoomPayload(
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
                                        .toList();
                            }
                        } catch (Exception e) {
                            // ignore uninitialized lazy rooms when detached
                        }
                    }
                    return new OrderCreatedOutboxPayload.SelectedOptionPayload(
                            step.getId(),
                            step.getType(),
                            step.getResourceId(),
                            step.getStatus(),
                            step.getPrice(),
                            roomsCount,
                            checkIn,
                            checkOut,
                            roomPayloads,
                            step.getType() == com.tamada.travel.orchestrator.model.BookingType.FLIGHT ? step.getDepartureDate() : null,
                            step.getType() == com.tamada.travel.orchestrator.model.BookingType.FLIGHT ? step.getArrivalDate() : null,
                            step.getType() == com.tamada.travel.orchestrator.model.BookingType.INSURANCE ? step.getInsurancePlan() : null,
                            step.getType() == com.tamada.travel.orchestrator.model.BookingType.INSURANCE ? step.getDurationDays() : null,
                            step.getProposedPrice());
                })
                .toList();

        return new OrderCreatedOutboxPayload(
                order.getId(),
                order.getStatus(),
                order.getBasePrice(),
                order.getServiceFee(),
                order.getTotalPrice(),
                contactPayload,
                groupComposition,
                selectedOptions,
                order.getCreatedAt() != null ? order.getCreatedAt() : Instant.now(),
                order.getFailureReason(),
                order.getUserMessage()
        );
    }
}
