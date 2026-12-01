ALTER TABLE booking_steps
    ADD COLUMN IF NOT EXISTS departure_date VARCHAR(30),
    ADD COLUMN IF NOT EXISTS arrival_date   VARCHAR(30),
    ADD COLUMN IF NOT EXISTS insurance_plan VARCHAR(30),
    ADD COLUMN IF NOT EXISTS duration_days  INTEGER,
    ADD COLUMN IF NOT EXISTS proposed_price NUMERIC(12, 2),
    ADD COLUMN IF NOT EXISTS previous_price NUMERIC(12, 2);

DO $$
BEGIN
    ALTER TABLE composite_orders
        DROP CONSTRAINT IF EXISTS chk_composite_orders_status;
    ALTER TABLE composite_orders
        ADD CONSTRAINT chk_composite_orders_status
            CHECK (status IN (
                'NEW', 'PROCESSING', 'AWAITING_USER_CONFIRMATION',
                'COMPLETED', 'FAILED', 'CANCELLING', 'CANCELLED'
            ));

    ALTER TABLE booking_steps
        DROP CONSTRAINT IF EXISTS chk_booking_steps_status;
    ALTER TABLE booking_steps
        ADD CONSTRAINT chk_booking_steps_status
            CHECK (status IN (
                'PENDING', 'PROCESSING', 'AWAITING_PRICE_CONFIRMATION',
                'CONFIRMED', 'FAILED', 'CANCELLING', 'CANCELLED'
            ));

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_insurance_plan') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_insurance_plan
                CHECK (insurance_plan IS NULL OR insurance_plan IN ('BASIC', 'EXTENDED'));
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_duration_days') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_duration_days
                CHECK (duration_days IS NULL OR duration_days >= 1);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_proposed_price') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_proposed_price
                CHECK (proposed_price IS NULL OR proposed_price >= 0);
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_booking_steps_previous_price') THEN
        ALTER TABLE booking_steps
            ADD CONSTRAINT chk_booking_steps_previous_price
                CHECK (previous_price IS NULL OR previous_price >= 0);
    END IF;
END $$;
