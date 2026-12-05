--liquibase formatted sql

--changeset mineberries:029-pickup-buyout
ALTER TABLE delivery_workflow ADD COLUMN purchase_at_pickup BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE courier_dispatch ADD COLUMN pickup_proof JSONB;
-- Earlier orders keep the accounting rule under which they were quoted.
