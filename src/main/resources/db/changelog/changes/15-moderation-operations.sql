--liquibase formatted sql

--changeset mineberries:022-moderation-operations
ALTER TABLE dispute ALTER COLUMN opener_id DROP NOT NULL,
    ADD COLUMN source VARCHAR(12) NOT NULL DEFAULT 'PLAYER',
    ADD COLUMN refund_operation_id BIGINT UNIQUE REFERENCES financial_operation (operation_id),
    DROP CONSTRAINT ck_dispute_admin,
    ADD CONSTRAINT ck_dispute_origin CHECK (
        (source = 'PLAYER' AND opener_id IS NOT NULL AND refund_operation_id IS NULL
            AND (status = 'OPEN' OR admin_id IS NOT NULL))
        OR (source = 'SYSTEM_LOSS' AND opener_id IS NULL AND admin_id IS NULL
            AND type = 'LOST' AND status = 'RESOLVED' AND refund_operation_id IS NOT NULL)
    );
CREATE UNIQUE INDEX uq_system_loss_case_order ON dispute (order_id) WHERE source = 'SYSTEM_LOSS';
CREATE INDEX idx_dispute_order_recent ON dispute (order_id, dispute_id DESC);
CREATE INDEX idx_dispute_open_hold ON dispute (order_id) WHERE status IN ('OPEN','IN_REVIEW');

ALTER TABLE dispute_attachment ADD COLUMN content BYTEA
    CHECK (content IS NULL OR octet_length(content) BETWEEN 1 AND 2097152);
CREATE INDEX idx_dispute_attachment_case ON dispute_attachment (dispute_id, attachment_id);
ALTER TABLE incident ADD COLUMN resolution TEXT;

--rollback ALTER TABLE incident DROP COLUMN resolution;
--rollback DROP INDEX idx_dispute_attachment_case;
--rollback ALTER TABLE dispute_attachment DROP COLUMN content;
--rollback DROP INDEX idx_dispute_open_hold, idx_dispute_order_recent, uq_system_loss_case_order;
--rollback ALTER TABLE dispute DROP CONSTRAINT ck_dispute_origin;
-- System-generated cases cannot be cast to player cases without inventing identities.
