package com.tamada.travel.orchestrator.service.orchestration;

import com.tamada.travel.orchestrator.exception.InvalidStateTransitionException;
import com.tamada.travel.orchestrator.observability.CorrelationIdContext;
import com.tamada.travel.orchestrator.observability.SagaMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Распределённая lease-блокировка саг поверх таблицы {@code saga_locks} в PostgreSQL.
 * <p>
 * В отличие от сессионного {@code pg_try_advisory_lock}, не удерживает физическое JDBC-соединение
 * из пула HikariCP на время выполнения медленных внешних HTTP-вызовов:
 * захват и освобождение выполняются за миллисекунды в коротких операциях, а при падении пода
 * аренда автоматически истекает по {@code locked_until}.
 */
@Slf4j
public class DatabaseLeaseSagaLock implements SagaLock {

    static final Duration DEFAULT_LEASE_DURATION = Duration.ofMinutes(5);

    private static final String ACQUIRE_LEASE_SQL = """
            INSERT INTO saga_locks (order_id, lock_owner, fencing_token, acquired_at, locked_until)
            VALUES (?, ?, 1, ?, ?)
            ON CONFLICT (order_id) DO UPDATE
                SET lock_owner = EXCLUDED.lock_owner,
                    fencing_token = saga_locks.fencing_token + 1,
                    acquired_at = EXCLUDED.acquired_at,
                    locked_until = EXCLUDED.locked_until
            WHERE saga_locks.locked_until < EXCLUDED.acquired_at
            """;

    private static final String RELEASE_LEASE_SQL =
            "DELETE FROM saga_locks WHERE order_id = ? AND lock_owner = ?";

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final Duration leaseDuration;
    private final String instanceId;
    private final SagaMetrics metrics;

    public DatabaseLeaseSagaLock(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, Clock.systemUTC(), DEFAULT_LEASE_DURATION, UUID.randomUUID().toString(), null);
    }

    public DatabaseLeaseSagaLock(
            JdbcTemplate jdbcTemplate,
            Clock clock,
            Duration leaseDuration,
            String instanceId,
            SagaMetrics metrics
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.leaseDuration = leaseDuration != null && !leaseDuration.isNegative() && !leaseDuration.isZero()
                ? leaseDuration
                : DEFAULT_LEASE_DURATION;
        this.instanceId = instanceId != null && !instanceId.isBlank() ? instanceId : UUID.randomUUID().toString();
        this.metrics = metrics;
    }

    @Override
    public <T> T executeWithLock(UUID orderId, Duration timeout, Supplier<T> action) {
        String lockOwner = instanceId + ":" + UUID.randomUUID();
        Instant now = Instant.now(clock);
        Instant lockedUntil = now.plus(leaseDuration);

        boolean acquired = tryAcquireLease(orderId, lockOwner, now, lockedUntil);
        if (!acquired) {
            if (metrics != null) {
                metrics.incrementLockConflict();
            }
            log.warn("Order {} is currently locked by another cluster node/process", orderId);
            throw new InvalidStateTransitionException(
                    "Order " + orderId + " is currently locked by another orchestration operation");
        }

        CorrelationIdContext.setOrderId(orderId);
        try {
            return action.get();
        } finally {
            CorrelationIdContext.clearOrderId();
            releaseLease(orderId, lockOwner);
        }
    }

    private boolean tryAcquireLease(UUID orderId, String lockOwner, Instant now, Instant lockedUntil) {
        try {
            int affected = jdbcTemplate.update(
                    ACQUIRE_LEASE_SQL,
                    orderId,
                    lockOwner,
                    Timestamp.from(now),
                    Timestamp.from(lockedUntil)
            );
            return affected > 0;
        } catch (DataAccessException ex) {
            log.error("Database lease lock acquisition error for order {}: {}", orderId, ex.getMessage(), ex);
            throw new InvalidStateTransitionException("Database lock acquisition error for order " + orderId, ex);
        }
    }

    private void releaseLease(UUID orderId, String lockOwner) {
        try {
            jdbcTemplate.update(RELEASE_LEASE_SQL, orderId, lockOwner);
        } catch (Exception ex) {
            log.warn("Failed to release database lease lock for order {} (owner={}): {}", orderId, lockOwner, ex.getMessage());
        }
    }
}
