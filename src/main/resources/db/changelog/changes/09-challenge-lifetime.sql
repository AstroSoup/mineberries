--liquibase formatted sql

--changeset mineberries:016-challenge-lifetime
ALTER TABLE auth_challenge ADD COLUMN expires_at TIMESTAMPTZ,
                           ADD COLUMN secrets_cleared_at TIMESTAMPTZ;

-- Apply the default to existing challenges without cutting short any code already issued.
UPDATE auth_challenge c
SET expires_at = GREATEST(c.created_at + INTERVAL '1 hour', (
    SELECT max(t.expires_at)
    FROM auth_verification_delivery d JOIN task t ON t.task_id = d.task_id
    WHERE d.challenge_id = c.challenge_id
));

ALTER TABLE auth_challenge ALTER COLUMN expires_at SET NOT NULL,
    ADD CONSTRAINT ck_auth_challenge_lifetime CHECK (expires_at > created_at),
    ADD CONSTRAINT ck_auth_challenge_cleared CHECK (
        secrets_cleared_at IS NULL OR (secrets_cleared_at >= expires_at AND pending_password IS NULL));

CREATE INDEX idx_auth_challenge_cleanup ON auth_challenge (expires_at, challenge_id)
    WHERE used_at IS NULL AND secrets_cleared_at IS NULL;

--rollback ALTER TABLE auth_challenge DROP CONSTRAINT ck_auth_challenge_lifetime, DROP CONSTRAINT ck_auth_challenge_cleared, DROP COLUMN expires_at, DROP COLUMN secrets_cleared_at;
