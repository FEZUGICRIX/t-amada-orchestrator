CREATE TABLE booking_step_external_ids (
    step_id uuid NOT NULL REFERENCES booking_steps(id) ON DELETE CASCADE,
    position integer NOT NULL,
    external_id varchar(255) NOT NULL,
    PRIMARY KEY (step_id, position),
    UNIQUE (step_id, external_id)
);
INSERT INTO booking_step_external_ids(step_id, position, external_id)
SELECT id, 0, external_id FROM booking_steps WHERE external_id IS NOT NULL AND external_id <> '';
