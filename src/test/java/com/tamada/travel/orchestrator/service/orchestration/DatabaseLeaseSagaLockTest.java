package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DatabaseLeaseSagaLockTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private JdbcTemplate jdbcTemplate;

    private DatabaseLeaseSagaLock lock;

    @BeforeEach
    void setUp() {
        lock = new DatabaseLeaseSagaLock(jdbcTemplate, FIXED_CLOCK, Duration.ofMinutes(5), "node-1", null);
    }

    @Test
    void shouldAcquireAndReleaseLeaseLockWithoutHoldingDbConnectionAcrossAction() {
        UUID orderId = UUID.randomUUID();

        when(jdbcTemplate.update(contains("INSERT INTO saga_locks"), eq(orderId), startsWith("node-1:"), any(Timestamp.class), any(Timestamp.class)))
                .thenReturn(1);
        when(jdbcTemplate.update(contains("DELETE FROM saga_locks"), eq(orderId), startsWith("node-1:")))
                .thenReturn(1);

        AtomicBoolean executed = new AtomicBoolean(false);
        String result = lock.executeWithLock(orderId, Duration.ZERO, () -> {
            executed.set(true);
            return "done";
        });

        assertEquals("done", result);
        assertTrue(executed.get());
        verify(jdbcTemplate).update(contains("INSERT INTO saga_locks"), eq(orderId), startsWith("node-1:"), any(Timestamp.class), any(Timestamp.class));
        verify(jdbcTemplate).update(contains("DELETE FROM saga_locks"), eq(orderId), startsWith("node-1:"));
    }

    @Test
    void shouldThrowInvalidStateTransitionExceptionWhenLeaseAlreadyHeld() {
        UUID orderId = UUID.randomUUID();

        when(jdbcTemplate.update(contains("INSERT INTO saga_locks"), eq(orderId), anyString(), any(Timestamp.class), any(Timestamp.class)))
                .thenReturn(0);

        assertThrows(InvalidStateTransitionException.class, () ->
                lock.executeWithLock(orderId, Duration.ZERO, () -> "should-not-run")
        );

        verify(jdbcTemplate, never()).update(contains("DELETE FROM saga_locks"), any(), any());
    }

    @Test
    void shouldReleaseLeaseEvenWhenActionThrows() {
        UUID orderId = UUID.randomUUID();

        when(jdbcTemplate.update(contains("INSERT INTO saga_locks"), eq(orderId), anyString(), any(Timestamp.class), any(Timestamp.class)))
                .thenReturn(1);

        assertThrows(IllegalStateException.class, () ->
                lock.executeWithLock(orderId, Duration.ZERO, () -> {
                    throw new IllegalStateException("boom");
                })
        );

        verify(jdbcTemplate).update(contains("DELETE FROM saga_locks"), eq(orderId), startsWith("node-1:"));
    }
}
