-- 1. Таблица распределённых lease-блокировок саг (без удержания соединений HikariCP на время HTTP-вызовов)
CREATE TABLE IF NOT EXISTS saga_locks
(
    order_id      UUID PRIMARY KEY,
    lock_owner    VARCHAR(128)                NOT NULL,
    fencing_token BIGINT                      NOT NULL DEFAULT 1,
    acquired_at   TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    locked_until  TIMESTAMP(6) WITH TIME ZONE NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_saga_locks_locked_until
    ON saga_locks (locked_until);

-- 2. Поля контролируемых повторных попыток и диагностики ошибок для Transactional Outbox
ALTER TABLE outbox_messages
    ADD COLUMN IF NOT EXISTS retry_count   INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMP(6) WITH TIME ZONE,
    ADD COLUMN IF NOT EXISTS last_error    TEXT;

CREATE INDEX IF NOT EXISTS idx_outbox_pending_retry
    ON outbox_messages (created_at ASC, next_retry_at ASC)
    WHERE status = 'PENDING';

CREATE OR REPLACE VIEW outbox AS
SELECT *
FROM outbox_messages;

-- 3. Оптимистичная блокировка для записей идемпотентности (защита от гонки при захвате просроченной блокировки)
ALTER TABLE idempotency_records
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

-- 4. Целевой индекс для выборки шагов заказа по статусу
CREATE INDEX IF NOT EXISTS idx_booking_steps_order_status
    ON booking_steps (composite_order_id, status);

-- 5. CHECK-ограничения доменных инвариантов на уровне БД
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_composite_orders_status') THEN
        ALTER TABLE composite_orders
            ADD CONSTRAINT chk_composite_orders_status
                CHECK (status IN ('NEW', 'PROCESSING', 'COMPLETED', 'FAILED', 'CANCELLING', 'CANCELLED'));
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_composite_orders_prices') THEN
        ALTER TABLE composite_orders
            ADD CONSTRAINT chk_composite_orders_prices
                CHECK (base_price >= 0 AND service_fee >= 0 AND total_price >= 0);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_status') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_status
                CHECK (status IN ('PENDING', 'PROCESSING', 'CONFIRMED', 'FAILED', 'CANCELLING', 'CANCELLED'));
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_type') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_type
                CHECK (type IN ('FLIGHT', 'HOTEL', 'INSURANCE', 'TRANSFER'));
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_price') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_price
                CHECK (price >= 0);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_hotel_rooms_price') THEN
        ALTER TABLE hotel_rooms
            ADD CONSTRAINT chk_hotel_rooms_price
                CHECK (price >= 0);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_outbox_messages_status') THEN
        ALTER TABLE outbox_messages
            ADD CONSTRAINT chk_outbox_messages_status
                CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'DEAD_LETTER'));
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_outbox_messages_retry_count') THEN
        ALTER TABLE outbox_messages
            ADD CONSTRAINT chk_outbox_messages_retry_count
                CHECK (retry_count >= 0);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_idempotency_records_status') THEN
        ALTER TABLE idempotency_records
            ADD CONSTRAINT chk_idempotency_records_status
                CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'FAILED'));
    END IF;
END $$;
