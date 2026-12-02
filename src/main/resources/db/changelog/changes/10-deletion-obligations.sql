--liquibase formatted sql

--changeset mineberries:017-deletion-obligation-indexes
CREATE INDEX idx_order_customer ON delivery_order (customer_id);
CREATE INDEX idx_order_seller ON delivery_order (seller_id) WHERE seller_id IS NOT NULL;
CREATE INDEX idx_cargo_incident_unresolved ON cargo_incident (order_id) WHERE status IN ('OPEN', 'RECOVERING');
CREATE INDEX idx_payment_frozen_payer ON payment (payer_id) WHERE status = 'FROZEN';
CREATE INDEX idx_payout_unsettled_seller ON seller_payout (seller_id) WHERE status IN ('PENDING', 'FAILED');
CREATE INDEX idx_compensation_pending_recipient ON compensation (recipient_id) WHERE status = 'PENDING';
CREATE INDEX idx_dispute_unresolved_opener ON dispute (opener_id) WHERE status IN ('OPEN', 'IN_REVIEW');
CREATE INDEX idx_seller_lot_unsold ON seller_lot (seller_id) WHERE sold_quantity < quantity;

--rollback DROP INDEX idx_seller_lot_unsold, idx_dispute_unresolved_opener, idx_compensation_pending_recipient, idx_payout_unsettled_seller, idx_payment_frozen_payer, idx_cargo_incident_unresolved, idx_order_seller, idx_order_customer;
