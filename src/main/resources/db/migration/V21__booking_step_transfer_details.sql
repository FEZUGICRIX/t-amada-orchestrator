-- Preserve supplied ISO offset strings, parsed and validated before dispatch.
ALTER TABLE booking_steps
    ADD COLUMN destination_address TEXT,
    ADD COLUMN outbound_time TEXT,
    ADD COLUMN return_time TEXT,
    ADD COLUMN transfer_route_type TEXT;
