ALTER TABLE booking_steps
    ADD COLUMN IF NOT EXISTS check_in  VARCHAR(30),
    ADD COLUMN IF NOT EXISTS check_out VARCHAR(30);

ALTER TABLE hotel_rooms
    ADD COLUMN IF NOT EXISTS room_id  UUID,
    ADD COLUMN IF NOT EXISTS quantity INTEGER NOT NULL DEFAULT 1;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_hotel_rooms_quantity') THEN
        ALTER TABLE hotel_rooms
            ADD CONSTRAINT chk_hotel_rooms_quantity
                CHECK (quantity >= 1);
    END IF;
END $$;
