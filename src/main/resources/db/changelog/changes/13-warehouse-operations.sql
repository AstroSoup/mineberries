--liquibase formatted sql

--changeset mineberries:020-warehouse-operations
ALTER TABLE item ADD COLUMN stack_size SMALLINT NOT NULL DEFAULT 64 CHECK (stack_size BETWEEN 1 AND 64);
ALTER TABLE warehouse ADD COLUMN revision BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN inventory_due BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN quarantine_slots BIGINT NOT NULL DEFAULT 0 CHECK (quarantine_slots >= 0);
ALTER TABLE stock_item ADD COLUMN quarantined BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE stock_item ALTER COLUMN max_quantity SET DEFAULT 2147483647;
ALTER TABLE inventory_check ADD COLUMN message_id UUID UNIQUE,
    ADD COLUMN stock_revision BIGINT, ADD COLUMN stale BOOLEAN NOT NULL DEFAULT FALSE, ADD COLUMN report JSONB;
ALTER TABLE inventory_discrepancy ALTER COLUMN item_id DROP NOT NULL, ADD COLUMN material VARCHAR(100);
ALTER TABLE inventory_discrepancy ADD CONSTRAINT ck_inventory_identity CHECK (item_id IS NOT NULL OR material IS NOT NULL);
CREATE UNIQUE INDEX uq_inventory_unknown_material ON inventory_discrepancy (check_id, material) WHERE item_id IS NULL;

CREATE TABLE warehouse_reservation (
    order_id BIGINT PRIMARY KEY REFERENCES delivery_order (order_id),
    warehouse_id BIGINT NOT NULL REFERENCES warehouse (warehouse_id),
    inbound BOOLEAN NOT NULL,
    slots INT NOT NULL CHECK (slots > 0),
    return_slots INT NOT NULL DEFAULT 0 CHECK (return_slots >= 0),
    state VARCHAR(10) NOT NULL DEFAULT 'HELD' CHECK (state IN ('HELD', 'CONSUMED', 'RELEASED'))
);
CREATE INDEX idx_reservation_warehouse ON warehouse_reservation (warehouse_id) WHERE state = 'HELD';

CREATE TABLE warehouse_parcel (
    order_id BIGINT PRIMARY KEY REFERENCES delivery_order (order_id),
    point_id BIGINT NOT NULL REFERENCES point (point_id),
    cleared_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_live_parcel_point ON warehouse_parcel (point_id) WHERE cleared_at IS NULL;

CREATE TABLE warehouse_work (
    message_id UUID PRIMARY KEY,
    order_id BIGINT NOT NULL REFERENCES warehouse_reservation (order_id),
    kind VARCHAR(10) NOT NULL CHECK (kind IN ('ALLOCATE', 'RELEASE', 'LOAD', 'INTAKE', 'RESTOCK')),
    state VARCHAR(10) NOT NULL DEFAULT 'SUBMITTED' CHECK (state IN ('SUBMITTED', 'CONFIRMED', 'REVIEW')),
    report JSONB,
    CONSTRAINT uq_warehouse_work UNIQUE (order_id, kind)
);

CREATE TABLE warehouse_intake_line (
    order_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    accepted_quantity INT NOT NULL CHECK (accepted_quantity >= 0),
    unit_price NUMERIC(12,2) NOT NULL CHECK (unit_price >= 0),
    PRIMARY KEY (order_id, item_id),
    FOREIGN KEY (order_id, item_id) REFERENCES order_item (order_id, item_id)
);

CREATE TABLE item_image (
    item_id BIGINT PRIMARY KEY REFERENCES item (item_id),
    media_type TEXT NOT NULL CHECK (media_type IN ('image/png','image/jpeg')),
    content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 2097152)
);

--rollback DROP TABLE item_image, warehouse_intake_line, warehouse_work, warehouse_parcel, warehouse_reservation;
--rollback DROP INDEX uq_inventory_unknown_material;
--rollback ALTER TABLE inventory_discrepancy DROP CONSTRAINT ck_inventory_identity, DROP COLUMN material;
--rollback ALTER TABLE inventory_check DROP COLUMN message_id, DROP COLUMN stock_revision, DROP COLUMN stale, DROP COLUMN report;
--rollback ALTER TABLE stock_item DROP COLUMN quarantined;
--rollback ALTER TABLE stock_item ALTER COLUMN max_quantity SET DEFAULT 1728;
--rollback ALTER TABLE warehouse DROP COLUMN revision, DROP COLUMN inventory_due, DROP COLUMN quarantine_slots;
--rollback ALTER TABLE item DROP COLUMN stack_size;
