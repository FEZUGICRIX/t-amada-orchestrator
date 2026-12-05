package com.tamada.travel.orchestrator;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class PerformanceIndexesMigrationIntegrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void shouldUpgradeExistingDataAndReplaceCleanupIndexWithoutLosingCompletedKeys() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .target("18")
                .load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        jdbc.update("""
                INSERT INTO idempotency_records
                    (idempotency_key, request_path, request_hash, status, created_at, locked_until)
                VALUES
                    ('completed', '/orders', 'hash', 'COMPLETED', now(), now() - interval '1 day'),
                    ('expired', '/orders', 'hash', 'IN_PROGRESS', now(), now() - interval '1 day'),
                    ('failed', '/orders', 'hash', 'FAILED', now(), now() - interval '1 day'),
                    ('active', '/orders', 'hash', 'IN_PROGRESS', now(), now() + interval '1 day')
                """);

        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load().migrate();

        assertTrue(Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT i.indisvalid AND i.indisready
                FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = 'idx_composite_orders_created_at_id'
                """, Boolean.class)));
        assertTrue(Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT i.indisvalid AND i.indisready
                FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = 'idx_idempotency_records_active_locked_until'
                """, Boolean.class)));
        assertNull(jdbc.queryForObject("SELECT to_regclass('idx_idempotency_records_locked_until_status')",
                String.class));
        assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM idempotency_records", Long.class));
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (var statement = connection.createStatement()) {
                // A tiny fixture favors seq scans; disable them only to verify generic-plan eligibility.
                statement.execute("SET enable_seqscan = off");
                statement.execute("SET plan_cache_mode = force_generic_plan");
                statement.execute("""
                        PREPARE expired_cleanup(timestamptz) AS
                        DELETE FROM idempotency_records WHERE locked_until < $1 AND status <> 'COMPLETED'
                        """);
                try (var result = statement.executeQuery("EXPLAIN EXECUTE expired_cleanup(now())")) {
                    StringBuilder plan = new StringBuilder();
                    while (result.next()) {
                        plan.append(result.getString(1)).append('\n');
                    }
                    assertTrue(plan.toString().contains("idx_idempotency_records_active_locked_until"),
                            plan.toString());
                }
            }
            return null;
        });
        assertEquals(2, jdbc.update("""
                DELETE FROM idempotency_records WHERE locked_until < now() AND status <> 'COMPLETED'
                """));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_records WHERE idempotency_key = 'completed'
                """, Long.class));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT count(*) FROM idempotency_records WHERE idempotency_key = 'active'
                """, Long.class));
    }
}
