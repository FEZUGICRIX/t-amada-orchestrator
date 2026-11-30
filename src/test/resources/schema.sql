CREATE TABLE IF NOT EXISTS shedlock
(
    name       VARCHAR(64)                 NOT NULL,
    lock_until TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    locked_at  TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    locked_by  VARCHAR(255)                NOT NULL,
    PRIMARY KEY (name)
);

CREATE TABLE IF NOT EXISTS saga_locks
(
    order_id      UUID PRIMARY KEY,
    lock_owner    VARCHAR(128)                NOT NULL,
    fencing_token BIGINT                      NOT NULL DEFAULT 1,
    acquired_at   TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    locked_until  TIMESTAMP(6) WITH TIME ZONE NOT NULL
);
