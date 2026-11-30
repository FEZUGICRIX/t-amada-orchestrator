package com.tamada.travel.orchestrator.observability;

import com.tamada.travel.orchestrator.model.OutboxStatus;
import com.tamada.travel.orchestrator.repository.OutboxRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Индикатор состояния Saga Orchestrator для Spring Boot Actuator (/actuator/health).
 * Проверяет состояние цепей Circuit Breaker и переполнение очереди Outbox.
 */
@Component("sagaOrchestrator")
@RequiredArgsConstructor
public class SagaOrchestratorHealthIndicator implements HealthIndicator {

    static final int OUTBOX_BACKLOG_WARNING_THRESHOLD = 1000;

    private final OutboxRepository outboxRepository;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    @Override
    public Health health() {
        Health.Builder builder = Health.up();
        Map<String, Object> details = new LinkedHashMap<>();

        boolean anyCircuitOpen = false;
        if (circuitBreakerRegistry != null) {
            Map<String, String> cbStates = new LinkedHashMap<>();
            for (CircuitBreaker cb : circuitBreakerRegistry.getAllCircuitBreakers()) {
                CircuitBreaker.State state = cb.getState();
                cbStates.put(cb.getName(), state.name());
                if (state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN) {
                    anyCircuitOpen = true;
                }
            }
            details.put("circuitBreakers", cbStates);
        }

        boolean backlogHigh = false;
        try {
            int pendingBatchCount = outboxRepository.findByStatusOrderByCreatedAtAsc(
                    OutboxStatus.PENDING,
                    PageRequest.of(0, OUTBOX_BACKLOG_WARNING_THRESHOLD + 1)
            ).getNumberOfElements();
            details.put("outboxPendingBatchCount", pendingBatchCount);
            if (pendingBatchCount >= OUTBOX_BACKLOG_WARNING_THRESHOLD) {
                backlogHigh = true;
            }
        } catch (Exception e) {
            details.put("outboxCheckError", e.getMessage());
        }

        if (anyCircuitOpen) {
            builder.status("CIRCUIT_OPEN").withDetails(details);
        } else if (backlogHigh) {
            builder.status("OUTBOX_BACKLOG_HIGH").withDetails(details);
        } else {
            builder.withDetails(details);
        }

        return builder.build();
    }
}
