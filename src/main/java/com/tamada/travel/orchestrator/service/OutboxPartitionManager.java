package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.config.OutboxPartitionProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Maintains daily outbox partitions using bounded DDL transactions on one advisory-locked session. */
@Service
@EnableConfigurationProperties(OutboxPartitionProperties.class)
@Slf4j
public class OutboxPartitionManager {

    static final String PARENT_TABLE = "outbox_messages";
    static final long ADVISORY_LOCK_KEY = 726491830241L;

    private static final DateTimeFormatter PARTITION_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy_MM_dd");
    private static final Pattern PARTITION_NAME_PATTERN = Pattern.compile("^outbox_messages_(\\d{4}_\\d{2}_\\d{2})$");
    private static final Pattern VALID_IDENTIFIER_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private final JdbcTemplate jdbcTemplate;
    private final OutboxPartitionProperties properties;
    private final Clock clock;

    public OutboxPartitionManager(JdbcTemplate jdbcTemplate, OutboxPartitionProperties properties, Clock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (properties.enabled()) {
            maintainPartitions();
        }
    }

    @Scheduled(
            fixedDelayString = "${outbox.partition.fixed-delay:1h}",
            initialDelayString = "${outbox.partition.initial-delay:30s}"
    )
    public void scheduledMaintainPartitions() {
        if (properties.enabled()) {
            maintainPartitions();
        }
    }

    public void maintainPartitions() {
        if (!isPostgresDatabase()) {
            log.debug("Skipping outbox partition maintenance: non-PostgreSQL database detected");
            return;
        }

        DataSource dataSource = jdbcTemplate.getDataSource();
        if (dataSource == null) return;
        if (TransactionSynchronizationManager.hasResource(dataSource)
                || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Partition maintenance requires an independent database session");
        }
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.getAutoCommit()) {
                throw new IllegalStateException("Partition maintenance requires auto-commit on entry");
            }
            TransactionSynchronizationManager.bindResource(dataSource, new ConnectionHolder(connection));
            try {
                maintainOnSession(connection);
            } finally {
                TransactionSynchronizationManager.unbindResource(dataSource);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to manage partition maintenance session", ex);
        }
    }

    private void maintainOnSession(Connection connection) throws SQLException {
        Boolean lockAcquired = jdbcTemplate.queryForObject(
                "SELECT pg_try_advisory_lock(?)", Boolean.class, ADVISORY_LOCK_KEY);
        if (!Boolean.TRUE.equals(lockAcquired)) {
            log.debug("Another instance holds outbox partition maintenance advisory lock, skipping");
            return;
        }
        try (AdvisoryLockSession ignored = new AdvisoryLockSession(connection)) {
            ensureFuturePartitions();
            cleanupExpiredPartitions();
        }
    }

    private final class AdvisoryLockSession implements AutoCloseable {
        private final Connection connection;

        private AdvisoryLockSession(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void close() {
            try {
                Boolean unlocked = jdbcTemplate.queryForObject(
                        "SELECT pg_advisory_unlock(?)", Boolean.class, ADVISORY_LOCK_KEY);
                if (!Boolean.TRUE.equals(unlocked)) {
                    throw new IllegalStateException("Session did not release partition advisory lock");
                }
            } catch (Exception ex) {
                try {
                    // Never return a pooled session carrying an advisory lock.
                    connection.abort(Runnable::run);
                } catch (SQLException abortFailure) {
                    ex.addSuppressed(abortFailure);
                }
                throw new IllegalStateException("Failed to release outbox partition advisory lock", ex);
            }
        }
    }

    private void inBoundedTransaction(Runnable action) {
        DataSource dataSource = java.util.Objects.requireNonNull(
                jdbcTemplate.getDataSource(), "Partition DDL requires a data source");
        ConnectionHolder holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource);
        if (holder == null) {
            throw new IllegalStateException("Partition DDL requires the maintenance session");
        }
        Connection connection = holder.getConnection();
        try {
            connection.setAutoCommit(false);
            try {
                jdbcTemplate.execute("SET LOCAL lock_timeout = '1s'");
                jdbcTemplate.execute("SET LOCAL statement_timeout = '5s'");
                action.run();
                connection.commit();
            } catch (Exception ex) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    ex.addSuppressed(rollbackFailure);
                    connection.abort(Runnable::run);
                    throw new IllegalStateException("Partition DDL rollback failed", ex);
                }
                throw ex;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to manage partition DDL transaction", ex);
        }
    }

    protected void ensureFuturePartitions() {
        LocalDate todayUtc = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        for (int offset = 0; offset <= properties.precreateDays(); offset++) {
            LocalDate targetDay = todayUtc.plusDays(offset);
            String partitionName = partitionNameFor(targetDay);
            String fromBound = targetDay.atStartOfDay(ZoneOffset.UTC).toString();
            String toBound = targetDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toString();

            String sql = String.format(
                    "CREATE TABLE IF NOT EXISTS %s PARTITION OF %s FOR VALUES FROM ('%s') TO ('%s')",
                    partitionName, PARENT_TABLE, fromBound, toBound
            );
            try {
                inBoundedTransaction(() -> jdbcTemplate.execute(sql));
                log.debug("Ensured outbox partition {} [{}, {})", partitionName, fromBound, toBound);
            } catch (Exception ex) {
                log.warn("Could not create outbox partition {}: {}", partitionName, ex.getMessage());
            }
        }
    }

    protected void cleanupExpiredPartitions() {
        LocalDate cutoffDate = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(properties.retentionDays());
        List<String> partitions = jdbcTemplate.queryForList(
                """
                SELECT c.relname
                FROM pg_inherits i
                JOIN pg_class p ON p.oid = i.inhparent
                JOIN pg_class c ON c.oid = i.inhrelid
                JOIN pg_namespace n ON n.oid = p.relnamespace
                WHERE n.nspname = current_schema()
                  AND p.relname = ?
                ORDER BY c.relname ASC
                """,
                String.class,
                PARENT_TABLE
        );

        for (String partitionName : partitions) {
            Matcher matcher = PARTITION_NAME_PATTERN.matcher(partitionName);
            if (!matcher.matches()) {
                continue;
            }

            LocalDate partitionDate = LocalDate.parse(matcher.group(1), PARTITION_DATE_FORMAT);
            if (!partitionDate.isBefore(cutoffDate)) {
                continue;
            }

            if (hasNonSentMessages(partitionName)) {
                log.warn("Skipping cleanup of outbox partition {} because it still contains non-SENT events", partitionName);
                continue;
            }

            try {
                inBoundedTransaction(() -> {
                    jdbcTemplate.execute("LOCK TABLE " + PARENT_TABLE + " IN ACCESS EXCLUSIVE MODE");
                    if (!hasNonSentMessages(partitionName)) {
                        detachAndDisposePartition(partitionName);
                    }
                });
            } catch (org.springframework.dao.DataAccessException ex) {
                log.warn("Could not clean up outbox partition {}; retrying next schedule: {}", partitionName, ex.getMessage());
            }
        }
    }

    private boolean hasNonSentMessages(String partitionName) {
        String safePartition = requireValidIdentifier(partitionName);
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM " + safePartition + " WHERE status <> 'SENT')",
                Boolean.class
        );
        return Boolean.TRUE.equals(exists);
    }

    private void detachAndDisposePartition(String partitionName) {
        String safePartition = requireValidIdentifier(partitionName);

        jdbcTemplate.execute("ALTER TABLE " + PARENT_TABLE + " DETACH PARTITION " + safePartition);

        if (properties.cleanupStrategy() == OutboxPartitionProperties.CleanupStrategy.ARCHIVE) {
            String safeSchema = requireValidIdentifier(properties.archiveSchema());
            jdbcTemplate.execute("CREATE SCHEMA IF NOT EXISTS " + safeSchema);
            jdbcTemplate.execute("ALTER TABLE " + safePartition + " SET SCHEMA " + safeSchema);
            log.info("Detached and archived expired outbox partition {} to schema {}", safePartition, safeSchema);
        } else {
            jdbcTemplate.execute("DROP TABLE IF EXISTS " + safePartition);
            log.info("Detached and dropped expired outbox partition {}", safePartition);
        }
    }

    protected boolean isPostgresDatabase() {
        DataSource dataSource = jdbcTemplate.getDataSource();
        if (dataSource == null) {
            return false;
        }
        try (Connection connection = dataSource.getConnection()) {
            String productName = connection.getMetaData().getDatabaseProductName();
            return productName != null && productName.toLowerCase().contains("postgresql");
        } catch (Exception ex) {
            log.debug("Failed to detect database product name: {}", ex.getMessage());
            return false;
        }
    }

    static String partitionNameFor(LocalDate utcDate) {
        return "outbox_messages_" + PARTITION_DATE_FORMAT.format(utcDate);
    }

    private static String requireValidIdentifier(String identifier) {
        if (identifier == null || !VALID_IDENTIFIER_PATTERN.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier: " + identifier);
        }
        return identifier;
    }
}
