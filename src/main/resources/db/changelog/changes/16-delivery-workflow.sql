--liquibase formatted sql

--changeset mineberries:023-delivery-workflow
ALTER TABLE delivery_order DROP CONSTRAINT ck_order_status,
    ADD CONSTRAINT ck_order_status CHECK (status IN (
        'OFFERED', 'AWAITING_PAYMENT', 'QUEUED', 'DISPATCHED', 'ASSIGNED', 'IN_TRANSIT', 'WAITING_RECIPIENT',
        'RECOVERING', 'CANCELLING', 'RESTOCKING', 'INTAKE', 'DELIVERED', 'CARGO_LOST', 'SETTLING', 'REVIEW',
        'DISPUTED', 'COMPLETED', 'CANCELLED'
    ));

CREATE TABLE delivery_workflow (
    order_id BIGINT PRIMARY KEY REFERENCES delivery_order (order_id),
    creator_id BIGINT NOT NULL REFERENCES app_user (user_id),
    idempotency_key VARCHAR(100) NOT NULL,
    request_hash BYTEA NOT NULL CHECK (octet_length(request_hash) = 32),
    goods_price NUMERIC(12,2) NOT NULL CHECK (goods_price >= 0),
    fee NUMERIC(12,2) NOT NULL CHECK (fee >= 0),
    cancel_requested_at TIMESTAMPTZ,
    delivered_point_id BIGINT REFERENCES point (point_id),
    plan VARCHAR(20) CHECK (plan IN ('COMPLETE', 'CANCEL', 'BLOCKED_RETURN', 'EMPTY_PICKUP', 'LOSS')),
    next_check_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_order_idempotency UNIQUE (creator_id, idempotency_key)
);
CREATE INDEX idx_workflow_due ON delivery_workflow (next_check_at, order_id);
CREATE INDEX idx_order_managed_player_closed ON delivery_order (order_id) WHERE closed_at IS NOT NULL;

CREATE TABLE warehouse_shortfall (
    order_id BIGINT NOT NULL REFERENCES warehouse_reservation (order_id),
    item_id BIGINT NOT NULL REFERENCES item (item_id),
    quantity INT NOT NULL CHECK (quantity > 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (order_id, item_id)
);

--rollback DROP TABLE warehouse_shortfall, delivery_workflow;
--rollback DROP INDEX idx_order_managed_player_closed;
-- Expanding historical order statuses is not reversible after orders have transitioned.
