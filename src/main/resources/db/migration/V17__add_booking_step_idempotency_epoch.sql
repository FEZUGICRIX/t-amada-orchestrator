ALTER TABLE booking_steps
    ADD COLUMN IF NOT EXISTS idempotency_epoch INTEGER NOT NULL DEFAULT 0;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_idempotency_epoch') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_idempotency_epoch
                CHECK (idempotency_epoch >= 0);
    END IF;
END $$;
