--liquibase formatted sql

--changeset mineberries:028-operational-workflows
CREATE INDEX idx_order_created_report ON delivery_order (created_at, order_id);
ALTER TABLE dispute DROP CONSTRAINT ck_dispute_origin;
ALTER TABLE dispute ADD CONSTRAINT ck_dispute_origin CHECK (
    (source = 'PLAYER' AND opener_id IS NOT NULL AND refund_operation_id IS NULL
        AND (status = 'OPEN' OR admin_id IS NOT NULL))
    OR (source = 'SYSTEM_LOSS' AND opener_id IS NULL AND admin_id IS NULL
        AND type = 'LOST' AND status = 'RESOLVED' AND refund_operation_id IS NOT NULL)
    OR (source = 'ADMIN_LOSS' AND opener_id IS NULL AND admin_id IS NOT NULL
        AND type = 'LOST' AND status = 'RESOLVED' AND refund_operation_id IS NULL)
);
CREATE UNIQUE INDEX uq_admin_loss_case_order ON dispute (order_id) WHERE source = 'ADMIN_LOSS';
