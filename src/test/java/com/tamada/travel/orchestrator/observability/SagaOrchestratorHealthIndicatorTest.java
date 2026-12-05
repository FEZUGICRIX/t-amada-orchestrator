package com.tamada.travel.orchestrator.observability;

import com.tamada.travel.orchestrator.repository.OutboxRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.health.contributor.Health;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.UUID;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SagaOrchestratorHealthIndicatorTest {

    @Mock
    private OutboxRepository outboxRepository;

    private CircuitBreakerRegistry registry;
    private SagaOrchestratorHealthIndicator healthIndicator;

    @BeforeEach
    void setUp() {
        registry = CircuitBreakerRegistry.of(CircuitBreakerConfig.ofDefaults());
        healthIndicator = new SagaOrchestratorHealthIndicator(outboxRepository, registry);
    }

    @Test
    void shouldReportUpWhenCircuitBreakersClosed() {
        registry.circuitBreaker("FLIGHT");
        registry.circuitBreaker("HOTEL");

        when(outboxRepository.findPendingIds(any(Pageable.class))).thenReturn(List.of());

        Health health = healthIndicator.health();

        assertEquals("UP", health.getStatus().getCode());
        assertNotNull(health.getDetails().get("circuitBreakers"));
        assertEquals(0, health.getDetails().get("outboxPendingBatchCount"));
    }

    @Test
    void shouldReportCircuitOpenWhenAnyCircuitBreakerIsOpen() {
        CircuitBreaker cb = registry.circuitBreaker("HOTEL");
        cb.transitionToOpenState();

        when(outboxRepository.findPendingIds(any(Pageable.class))).thenReturn(List.of(UUID.randomUUID()));

        Health health = healthIndicator.health();

        assertEquals("CIRCUIT_OPEN", health.getStatus().getCode());
        assertEquals(1, health.getDetails().get("outboxPendingBatchCount"));
    }

    @Test
    void shouldReportOutboxBacklogHighWhenPendingMessagesReachThreshold() {
        when(outboxRepository.findPendingIds(any(Pageable.class)))
                .thenReturn(Collections.nCopies(1000, UUID.randomUUID()));

        Health health = healthIndicator.health();

        assertEquals("OUTBOX_BACKLOG_HIGH", health.getStatus().getCode());
        assertEquals(1000, health.getDetails().get("outboxPendingBatchCount"));
    }

    @Test
    void shouldReportUpBelowBacklogThreshold() {
        when(outboxRepository.findPendingIds(any(Pageable.class)))
                .thenReturn(Collections.nCopies(999, UUID.randomUUID()));

        Health health = healthIndicator.health();

        assertEquals("UP", health.getStatus().getCode());
        assertEquals(999, health.getDetails().get("outboxPendingBatchCount"));
    }

    @Test
    void shouldBoundBacklogProbeAndKeepCircuitOpenPriority() {
        registry.circuitBreaker("HOTEL").transitionToForcedOpenState();
        when(outboxRepository.findPendingIds(PageRequest.of(0, 1001)))
                .thenReturn(Collections.nCopies(1001, UUID.randomUUID()));

        Health health = healthIndicator.health();

        assertEquals("CIRCUIT_OPEN", health.getStatus().getCode());
        assertEquals(1001, health.getDetails().get("outboxPendingBatchCount"));
    }

    @Test
    void shouldExposeOutboxFailureWithoutChangingHealthStatus() {
        when(outboxRepository.findPendingIds(any(Pageable.class)))
                .thenThrow(new IllegalStateException("database unavailable"));

        Health health = healthIndicator.health();

        assertEquals("UP", health.getStatus().getCode());
        assertEquals("database unavailable", health.getDetails().get("outboxCheckError"));
        assertFalse(health.getDetails().containsKey("outboxPendingBatchCount"));
    }
}
