-- Concurrent builds allow application writes while these existing tables are indexed.
-- Flyway uses session advisory locks (spring.flyway.postgresql.transactional-lock=false)
-- and this migration's .sql.conf disables the surrounding transaction.
-- External Flyway runners must also set flyway.postgresql.transactional.lock=false.
--
-- Failure recovery: concurrent DDL is not atomic. Inspect pg_index.indisvalid and
-- pg_index.indisready for BOTH new indexes after an interrupted/failed migration.
-- Before repairing Flyway and retrying V19, drop any indexes created by this V19
-- attempt with DROP INDEX CONCURRENTLY, including a valid first index if the second
-- failed. Do not mark the migration successful while either index is invalid.
-- Deliberately omit IF NOT EXISTS so an invalid leftover index cannot be skipped.

-- Status-leading indexes do not support the unfiltered newest-orders list.
-- This additional index costs one entry per order; keep the filtered-query indexes.
CREATE INDEX CONCURRENTLY idx_composite_orders_created_at_id
    ON composite_orders (created_at DESC, id DESC);

-- Match cleanupExpiredLocks' literal non-COMPLETED predicate. Completed responses
-- and their replay guarantee are retained; they no longer occupy this cleanup index.
CREATE INDEX CONCURRENTLY idx_idempotency_records_active_locked_until
    ON idempotency_records (locked_until)
    WHERE status <> 'COMPLETED';

-- Only after the replacement build succeeds, remove the V9 full-table index.
-- Current replay/access paths use the primary key; the expiration range is only
-- queried for non-COMPLETED records. Avoid maintaining both cleanup indexes on writes.
DROP INDEX CONCURRENTLY IF EXISTS idx_idempotency_records_locked_until_status;
