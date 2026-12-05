package com.tamada.travel.orchestrator.service.sse;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tamada.travel.orchestrator.dto.error.StepErrorDetailsResponse;
import com.tamada.travel.orchestrator.model.BookingStatus;
import com.tamada.travel.orchestrator.model.BookingType;
import com.tamada.travel.orchestrator.model.CompositeOrder;
import com.tamada.travel.orchestrator.model.OrderStatus;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import io.micrometer.core.instrument.Gauge;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Сервис управления подписками и отправки Server-Sent Events (SSE) клиентам.
 * Обеспечивает:
 * - изоляцию событий по заказам;
 * - немедленное завершение без утечки ресурсов для уже терминальных заказов;
 * - поддержку переподключения по {@code Last-Event-ID} через ограниченный кольцевой буфер;
 * - периодические keep-alive heartbeats с удалением оборванных соединений;
 * - метрику активных SSE-подключений.
 */
@Service
@Slf4j
public class OrderSseService {

    private static final long DEFAULT_TIMEOUT_MS = Duration.ofMinutes(10).toMillis();
    private static final int MAX_EMITTERS_PER_ORDER = 50;
    private static final int MAX_EVENT_HISTORY_PER_ORDER = 50;
    private static final int MAX_HISTORY_ORDERS = 1000;

    private final Map<UUID, List<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicLong> eventSequences = new ConcurrentHashMap<>();
    // Protect history admission, sequence assignment and eviction with one short lock.
    // Emitter sends and completion callbacks must always run outside this lock.
    private final Object historyLock = new Object();
    private final Map<UUID, Deque<SequencedEvent>> eventHistory = new LinkedHashMap<>();
    private final OrderEventBroadcaster broadcaster;

    public OrderSseService(OrderEventBroadcaster broadcaster) {
        this(broadcaster, null);
    }

    @Autowired
    public OrderSseService(OrderEventBroadcaster broadcaster, SagaMetrics metrics) {
        this.broadcaster = broadcaster;
        if (this.broadcaster != null) {
            this.broadcaster.setConsumer(this::deliverToLocalEmitters);
        }
        if (metrics != null && metrics.getRegistry() != null) {
            Gauge.builder("orchestrator.sse.connections.active", this, OrderSseService::getActiveConnectionCount)
                    .description("Current number of active SSE client connections")
                    .register(metrics.getRegistry());
        }
    }

    public int getActiveConnectionCount() {
        return emitters.values().stream().mapToInt(List::size).sum();
    }

    public SseEmitter subscribe(UUID orderId, CompositeOrder currentOrder) {
        return subscribe(orderId, currentOrder, null);
    }

    public SseEmitter subscribe(UUID orderId, CompositeOrder currentOrder, String lastEventId) {
        SseEmitter emitter = new SseEmitter(DEFAULT_TIMEOUT_MS);

        if (currentOrder != null) {
            OrderStatus status = currentOrder.getStatus();
            if (status == OrderStatus.COMPLETED || status == OrderStatus.CANCELLED) {
                sendEphemeralEvent(emitter, "connected", orderId + ":0", Map.of(
                        "orderId", orderId,
                        "message", "Subscribed to order events",
                        "currentStatus", status.name(),
                        "timestamp", Instant.now().toString()
                ));
                if (!replayMissedEvents(orderId, emitter, lastEventId)) {
                    if (status == OrderStatus.COMPLETED) {
                        sendEphemeralEvent(emitter, "order-completed", orderId + ":terminal", Map.of(
                                "orderId", orderId,
                                "status", OrderStatus.COMPLETED.name(),
                                "timestamp", Instant.now().toString()
                        ));
                    } else {
                        sendEphemeralEvent(emitter, "order-cancelled", orderId + ":terminal", Map.of(
                                "orderId", orderId,
                                "status", OrderStatus.CANCELLED.name(),
                                "failureReason", currentOrder.getFailureReason() != null ? currentOrder.getFailureReason() : "",
                                "userMessage", currentOrder.getUserMessage() != null ? currentOrder.getUserMessage() : "",
                                "timestamp", Instant.now().toString()
                        ));
                    }
                }
                emitter.complete();
                return emitter;
            }
        }

        emitter.onCompletion(() -> removeEmitter(orderId, emitter));
        emitter.onTimeout(() -> removeEmitter(orderId, emitter));
        emitter.onError(e -> removeEmitter(orderId, emitter));

        var admitted = new java.util.concurrent.atomic.AtomicBoolean();
        synchronized (historyLock) {
            emitters.compute(orderId, (id, current) -> {
                List<SseEmitter> orderEmitters = current != null ? current : new CopyOnWriteArrayList<>();
                if (orderEmitters.size() < MAX_EMITTERS_PER_ORDER) {
                    orderEmitters.add(emitter);
                    admitted.set(true);
                }
                return orderEmitters;
            });
        }
        if (!admitted.get()) {
            log.warn("Max SSE subscribers ({}) reached for order {}", MAX_EMITTERS_PER_ORDER, orderId);
            emitter.completeWithError(new IllegalStateException("Too many active SSE subscribers for order " + orderId));
            return emitter;
        }

        sendEphemeralEvent(emitter, "connected", orderId + ":0", Map.of(
                "orderId", orderId,
                "message", "Subscribed to order events",
                "currentStatus", currentOrder != null ? currentOrder.getStatus().name() : "UNKNOWN",
                "timestamp", Instant.now().toString()
        ));

        replayMissedEvents(orderId, emitter, lastEventId);
        return emitter;
    }

    public void publishOrderStatus(UUID orderId, OrderStatus status) {
        publish(orderId, OrderEvent.of("order-status", orderId, Map.of(
                "orderId", orderId,
                "status", status.name(),
                "timestamp", Instant.now().toString()
        )));
    }

    public void publishStepStatus(UUID orderId, UUID stepId, BookingType type, BookingStatus status, String externalId) {
        publish(orderId, OrderEvent.of("step-status", orderId, new StepStatusPayload(
                orderId,
                stepId,
                type,
                status.name(),
                externalId,
                Instant.now()
        )));
    }

    public void publishStepPriceChanged(
            UUID orderId,
            UUID stepId,
            BookingType type,
            java.math.BigDecimal oldPrice,
            java.math.BigDecimal newPrice,
            String userMessage
    ) {
        publish(orderId, OrderEvent.of("step-price-changed", orderId, new StepPriceChangedPayload(
                orderId,
                stepId,
                type,
                BookingStatus.AWAITING_PRICE_CONFIRMATION.name(),
                oldPrice,
                newPrice,
                userMessage,
                Instant.now()
        )));
    }

    public void publishOrderAwaitingConfirmation(
            UUID orderId,
            java.math.BigDecimal currentTotalPrice,
            java.math.BigDecimal proposedTotalPrice,
            String userMessage
    ) {
        publish(orderId, OrderEvent.of("order-awaiting-confirmation", orderId, new OrderAwaitingConfirmationPayload(
                orderId,
                OrderStatus.AWAITING_USER_CONFIRMATION.name(),
                currentTotalPrice,
                proposedTotalPrice,
                userMessage,
                Instant.now()
        )));
    }

    public void publishStepFailed(
            UUID orderId,
            UUID stepId,
            BookingType type,
            String errorCode,
            Integer httpStatus,
            String errorMessage,
            String userMessage,
            StepErrorDetailsResponse details
    ) {
        publish(orderId, OrderEvent.of("step-failed", orderId, new StepFailedPayload(
                orderId,
                stepId,
                type,
                BookingStatus.FAILED.name(),
                errorCode,
                httpStatus,
                errorMessage,
                userMessage,
                details,
                Instant.now()
        )));
    }

    public void publishStepCancelled(
            UUID orderId,
            UUID stepId,
            BookingType type,
            BookingStatus status,
            String cancellationReason,
            String userMessage
    ) {
        publish(orderId, OrderEvent.of("step-cancelled", orderId, new StepCancelledPayload(
                orderId,
                stepId,
                type,
                status.name(),
                cancellationReason,
                userMessage,
                Instant.now()
        )));
    }

    public void publishOrderCompleted(UUID orderId) {
        publish(orderId, OrderEvent.of("order-completed", orderId, Map.of(
                "orderId", orderId,
                "status", OrderStatus.COMPLETED.name(),
                "timestamp", Instant.now().toString()
        )));
        completeEmitters(orderId);
    }

    public void publishOrderCancelled(UUID orderId, String failureReason, String userMessage) {
        publish(orderId, OrderEvent.of("order-cancelled", orderId, Map.of(
                "orderId", orderId,
                "status", OrderStatus.CANCELLED.name(),
                "failureReason", failureReason != null ? failureReason : "",
                "userMessage", userMessage != null ? userMessage : "",
                "timestamp", Instant.now().toString()
        )));
        completeEmitters(orderId);
    }

    private void publish(UUID orderId, OrderEvent event) {
        if (broadcaster != null) {
            broadcaster.broadcast(event);
        } else {
            deliverToLocalEmitters(event);
        }
    }

    public void deliverToLocalEmitters(OrderEvent event) {
        if (event == null || event.orderId() == null) {
            return;
        }
        UUID orderId = event.orderId();
        String eventId;
        synchronized (historyLock) {
            long seq = eventSequences.computeIfAbsent(orderId, k -> new AtomicLong(0)).incrementAndGet();
            eventId = orderId + ":" + seq;
            recordEvent(orderId, new SequencedEvent(seq, eventId, event));
        }

        List<SseEmitter> orderEmitters = emitters.get(orderId);
        if (orderEmitters == null || orderEmitters.isEmpty()) {
            return;
        }

        for (SseEmitter emitter : orderEmitters) {
            sendToEmitter(orderId, emitter, eventId, event);
        }
    }

    @Scheduled(fixedDelay = 25000)
    public void sendHeartbeats() {
        for (Map.Entry<UUID, List<SseEmitter>> entry : emitters.entrySet()) {
            UUID orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (Exception ex) {
                    log.debug("Removing dead SSE emitter during heartbeat for order {}: {}", orderId, ex.getMessage());
                    removeEmitter(orderId, emitter);
                    try {
                        emitter.completeWithError(ex);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private boolean replayMissedEvents(UUID orderId, SseEmitter emitter, String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return false;
        }
        long lastSeq = parseSequence(orderId, lastEventId);
        if (lastSeq < 0) {
            return false;
        }
        List<SequencedEvent> history;
        synchronized (historyLock) {
            Deque<SequencedEvent> retained = eventHistory.get(orderId);
            history = retained == null ? List.of() : List.copyOf(retained);
        }
        if (history.isEmpty()) {
            return false;
        }
        boolean replayed = false;
        for (SequencedEvent recorded : history) {
            if (recorded.sequence() > lastSeq) {
                sendToEmitter(orderId, emitter, recorded.eventId(), recorded.event());
                replayed = true;
            }
        }
        return replayed;
    }

    private long parseSequence(UUID orderId, String lastEventId) {
        String trimmed = lastEventId.trim();
        String prefix = orderId + ":";
        if (trimmed.startsWith(prefix)) {
            trimmed = trimmed.substring(prefix.length());
        }
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    // Called only under historyLock. ArrayDeque size/add/remove are constant time.
    private void recordEvent(UUID orderId, SequencedEvent sequencedEvent) {
        Deque<SequencedEvent> deque = eventHistory.get(orderId);
        if (deque == null) {
            if (eventHistory.size() >= MAX_HISTORY_ORDERS) {
                var oldest = eventHistory.keySet().iterator();
                UUID evicted = oldest.next();
                oldest.remove();
                discardUnusedSequence(evicted);
            }
            deque = new ArrayDeque<>(MAX_EVENT_HISTORY_PER_ORDER);
            eventHistory.put(orderId, deque);
        }
        if (deque.size() == MAX_EVENT_HISTORY_PER_ORDER) {
            deque.removeFirst();
        }
        deque.addLast(sequencedEvent);
    }

    private void discardUnusedSequence(UUID orderId) {
        if (!eventHistory.containsKey(orderId) && !emitters.containsKey(orderId)) {
            eventSequences.remove(orderId);
        }
    }

    private void sendEphemeralEvent(SseEmitter emitter, String eventType, String eventId, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .name(eventType)
                    .id(eventId)
                    .data(data));
        } catch (IOException | IllegalStateException e) {
            log.debug("Failed to send SSE event {}: {}", eventType, e.getMessage());
            emitter.completeWithError(e);
        }
    }

    private void sendToEmitter(UUID orderId, SseEmitter emitter, String eventId, OrderEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .name(event.eventType())
                    .id(eventId)
                    .data(event.data()));
        } catch (IOException | IllegalStateException e) {
            log.debug("Failed to send SSE event to emitter for order {}: {}", orderId, e.getMessage());
            removeEmitter(orderId, emitter);
            emitter.completeWithError(e);
        }
    }

    private void completeEmitters(UUID orderId) {
        List<SseEmitter> orderEmitters;
        synchronized (historyLock) {
            orderEmitters = emitters.remove(orderId);
            discardUnusedSequence(orderId);
        }
        if (orderEmitters != null) {
            for (SseEmitter emitter : orderEmitters) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        synchronized (historyLock) {
            emitters.computeIfPresent(orderId, (id, orderEmitters) -> {
                orderEmitters.remove(emitter);
                return orderEmitters.isEmpty() ? null : orderEmitters;
            });
            discardUnusedSequence(orderId);
        }
    }

    private record SequencedEvent(long sequence, String eventId, OrderEvent event) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepStatusPayload(
            UUID orderId,
            UUID stepId,
            BookingType type,
            String status,
            String externalId,
            Instant timestamp
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepFailedPayload(
            UUID orderId,
            UUID stepId,
            BookingType type,
            String status,
            String errorCode,
            Integer httpStatus,
            String errorMessage,
            String userMessage,
            StepErrorDetailsResponse errorDetails,
            Instant timestamp
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepCancelledPayload(
            UUID orderId,
            UUID stepId,
            BookingType type,
            String status,
            String cancellationReason,
            String userMessage,
            Instant timestamp
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StepPriceChangedPayload(
            UUID orderId,
            UUID stepId,
            BookingType type,
            String status,
            java.math.BigDecimal oldPrice,
            java.math.BigDecimal newPrice,
            String userMessage,
            Instant timestamp
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderAwaitingConfirmationPayload(
            UUID orderId,
            String status,
            java.math.BigDecimal currentTotalPrice,
            java.math.BigDecimal proposedTotalPrice,
            String userMessage,
            Instant timestamp
    ) {
    }
}
