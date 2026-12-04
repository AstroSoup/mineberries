--liquibase formatted sql

--changeset mineberries:025-terminal-task-retention
ALTER TABLE auth_verification_delivery ADD COLUMN expires_at TIMESTAMPTZ;
UPDATE auth_verification_delivery d SET expires_at = COALESCE(t.expires_at,d.issued_at)
FROM task t WHERE t.task_id = d.task_id;
ALTER TABLE auth_verification_delivery ALTER COLUMN expires_at SET NOT NULL,
    DROP CONSTRAINT auth_verification_delivery_task_id_fkey;
CREATE INDEX idx_task_terminal_processed ON task (processed_at, task_id)
    WHERE processed_at IS NOT NULL AND state IN ('COMPLETED','FAILED','CANCELLED');

--rollback DROP INDEX idx_task_terminal_processed;
-- Retention permanently removes old task records, so the former task foreign key cannot be restored.
