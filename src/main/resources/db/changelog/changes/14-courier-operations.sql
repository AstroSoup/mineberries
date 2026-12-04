--liquibase formatted sql

--changeset mineberries:021-courier-operations
-- Draft courier passwords were plaintext. They are intentionally unrecoverable; re-enrol old couriers.
ALTER TABLE courier DROP COLUMN password;
ALTER TABLE courier ADD COLUMN registration VARCHAR(16) NOT NULL DEFAULT 'UNCONFIGURED'
    CHECK (registration IN ('UNCONFIGURED', 'PENDING', 'REGISTERED', 'DRAINING', 'DRAINED', 'REVIEW')),
    ADD COLUMN command_id UUID UNIQUE,
    ADD COLUMN reported_state VARCHAR(8) CHECK (reported_state IN ('READY', 'BUSY', 'OFFLINE')),
    ADD COLUMN registry_at TIMESTAMPTZ,
    ADD COLUMN last_position JSONB,
    ADD COLUMN position_at TIMESTAMPTZ;
CREATE UNIQUE INDEX uq_courier_nickname_ci ON courier (lower(mc_nickname));

CREATE TABLE courier_registry_poll (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    message_id UUID,
    requested_at TIMESTAMPTZ,
    observed_at TIMESTAMPTZ
);
INSERT INTO courier_registry_poll DEFAULT VALUES;

CREATE TABLE courier_dispatch (
    order_id BIGINT PRIMARY KEY REFERENCES delivery_order (order_id),
    message_id UUID NOT NULL UNIQUE,
    courier_id BIGINT REFERENCES courier (courier_id),
    assigned_name VARCHAR(16),
    started_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    picked_up_at TIMESTAMPTZ,
    blocked_at TIMESTAMPTZ,
    death_at TIMESTAMPTZ,
    last_position JSONB,
    position_at TIMESTAMPTZ,
    terminal_at TIMESTAMPTZ,
    report JSONB,
    inconsistent BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX uq_dispatch_live_courier ON courier_dispatch (courier_id) WHERE terminal_at IS NULL;
CREATE INDEX idx_dispatch_active ON courier_dispatch (order_id) WHERE terminal_at IS NULL;

--rollback DROP TABLE courier_dispatch, courier_registry_poll;
--rollback DROP INDEX uq_courier_nickname_ci;
--rollback ALTER TABLE courier DROP COLUMN registration, DROP COLUMN command_id, DROP COLUMN reported_state, DROP COLUMN registry_at, DROP COLUMN last_position, DROP COLUMN position_at;
--rollback ALTER TABLE courier ADD COLUMN password VARCHAR(64) NOT NULL DEFAULT '';
