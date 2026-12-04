ALTER TABLE booking_steps ADD COLUMN flight_direction VARCHAR(20);

-- Historical flights had no direction: retain their stored creation order.
WITH ranked_flights AS (
    SELECT id, ROW_NUMBER() OVER (
        PARTITION BY composite_order_id ORDER BY created_at, id
    ) AS position
    FROM booking_steps
    WHERE type = 'FLIGHT'
)
UPDATE booking_steps
SET flight_direction = CASE WHEN ranked_flights.position = 1 THEN 'OUTBOUND' ELSE 'RETURN' END
FROM ranked_flights
WHERE booking_steps.id = ranked_flights.id;

ALTER TABLE booking_steps ADD CONSTRAINT chk_booking_step_flight_direction CHECK (
    (type = 'FLIGHT' AND flight_direction IS NOT NULL AND flight_direction IN ('OUTBOUND', 'RETURN'))
    OR (type <> 'FLIGHT' AND flight_direction IS NULL)
);
