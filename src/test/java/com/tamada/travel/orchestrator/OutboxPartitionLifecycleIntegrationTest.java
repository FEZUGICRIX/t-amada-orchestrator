package com.tamada.travel.orchestrator;

import com.tamada.travel.orchestrator.config.OutboxPartitionProperties;
import com.tamada.travel.orchestrator.service.OutboxPartitionManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class OutboxPartitionLifecycleIntegrationTest {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private static JdbcTemplate jdbc;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"), ZoneOffset.UTC);

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }

    @BeforeEach
    void seed() {
        jdbc.execute("DROP TABLE IF EXISTS outbox_archive.outbox_messages_2026_11_18");
        jdbc.execute("DROP TABLE IF EXISTS outbox_messages_2026_11_18");
        jdbc.execute("DROP TABLE IF EXISTS outbox_messages_2026_11_19");
        jdbc.execute("CREATE TABLE outbox_messages_2026_11_18 PARTITION OF outbox_messages FOR VALUES FROM ('2026-11-18') TO ('2026-11-19')");
        jdbc.execute("CREATE TABLE outbox_messages_2026_11_19 PARTITION OF outbox_messages FOR VALUES FROM ('2026-11-19') TO ('2026-11-20')");
        insert("2026-11-18T12:00:00Z", "SENT");
        insert("2026-11-19T12:00:00Z", "PENDING");
    }

    @Test
    void shouldDropExpiredSentPartitionWithDefaultPresentAndKeepPendingEvents() {
        assertDoesNotThrow(() -> manager(jdbc, OutboxPartitionProperties.CleanupStrategy.DROP, CLOCK).maintainPartitions());

        assertNull(jdbc.queryForObject("SELECT to_regclass('outbox_messages_2026_11_18')", String.class));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM outbox_messages_2026_11_19 WHERE status='PENDING'", Long.class));
        assertDefaultAttached();
    }

    @Test
    void shouldArchiveExpiredPartitionAtomicallyAndPreserveRows() {
        assertDoesNotThrow(() -> manager(jdbc, OutboxPartitionProperties.CleanupStrategy.ARCHIVE, CLOCK).maintainPartitions());

        assertNull(jdbc.queryForObject("SELECT to_regclass('public.outbox_messages_2026_11_18')", String.class));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM outbox_archive.outbox_messages_2026_11_18 WHERE status='SENT'", Long.class));
        assertDefaultAttached();
    }

    @Test
    void shouldReleaseSessionLockWhenPoolRotatesPhysicalConnections() throws Exception {
        try (var rotating = new RotatingDataSource()) {
            // No expired partitions for this date: isolate session ownership from DETACH behavior.
            Clock earlier = Clock.fixed(Instant.parse("2026-11-17T12:00:00Z"), ZoneOffset.UTC);
            manager(new JdbcTemplate(rotating), OutboxPartitionProperties.CleanupStrategy.DROP, earlier).maintainPartitions();

            int leftoverLocks = 0;
            for (Connection physical : rotating.connections) {
                try (var statement = physical.createStatement();
                     var rows = statement.executeQuery("SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND pid=pg_backend_pid()")) {
                    rows.next();
                    leftoverLocks += rows.getInt(1);
                }
            }
            assertEquals(0, leftoverLocks, "Maintenance must unlock the same physical session it locked");
        }
    }

    @Test
    void shouldSkipContendedCleanupAndSucceedAfterReaderFinishes() throws Exception {
        try (Connection reader = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            reader.setAutoCommit(false);
            try (var statement = reader.createStatement();
                 var ignored = statement.executeQuery("SELECT id FROM outbox_messages LIMIT 1")) {
                assertDoesNotThrow(() -> manager(jdbc, OutboxPartitionProperties.CleanupStrategy.DROP, CLOCK).maintainPartitions());
                assertNotNull(jdbc.queryForObject("SELECT to_regclass('outbox_messages_2026_11_18')", String.class));
            } finally {
                reader.rollback();
            }
        }
        manager(jdbc, OutboxPartitionProperties.CleanupStrategy.DROP, CLOCK).maintainPartitions();
        assertNull(jdbc.queryForObject("SELECT to_regclass('outbox_messages_2026_11_18')", String.class));
    }

    private static OutboxPartitionManager manager(JdbcTemplate template, OutboxPartitionProperties.CleanupStrategy strategy, Clock clock) {
        return new OutboxPartitionManager(template, new OutboxPartitionProperties(true, 1, 7, strategy,
                "outbox_archive", Duration.ofHours(1), Duration.ofSeconds(30)), clock);
    }

    private void insert(String createdAt, String status) {
        jdbc.update("""
                INSERT INTO outbox_messages(id, aggregate_type, aggregate_id, event_type, payload, status, created_at)
                VALUES (?, 'COMPOSITE_ORDER', ?, 'ORDER_CREATED', '{}', ?, ?)
                """, UUID.randomUUID(), UUID.randomUUID().toString(), status, java.sql.Timestamp.from(Instant.parse(createdAt)));
    }

    private void assertDefaultAttached() {
        assertEquals(1L, jdbc.queryForObject("""
                SELECT count(*) FROM pg_inherits
                WHERE inhparent='outbox_messages'::regclass AND inhrelid='outbox_messages_default'::regclass
                """, Long.class));
    }

    /** Returns successive sessions while close() returns a lease, as a rotating pool may do. */
    private static final class RotatingDataSource extends AbstractDataSource implements AutoCloseable {
        private final List<Connection> connections = new ArrayList<>();
        private final AtomicInteger next = new AtomicInteger();

        private RotatingDataSource() throws SQLException {
            for (int index = 0; index < 3; index++) {
                connections.add(DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
            }
        }

        @Override
        public Connection getConnection() {
            Connection physical = connections.get(Math.floorMod(next.getAndIncrement(), connections.size()));
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("close")) return null;
                        try {
                            return method.invoke(physical, arguments);
                        } catch (InvocationTargetException exception) {
                            throw exception.getCause();
                        }
                    });
        }

        @Override
        public Connection getConnection(String username, String password) {
            return getConnection();
        }

        @Override
        public void close() throws SQLException {
            for (Connection connection : connections) connection.close();
        }
    }
}
