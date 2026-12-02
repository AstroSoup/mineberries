--liquibase formatted sql

--changeset mineberries:015-account-auth
ALTER TABLE app_user
    ALTER COLUMN password_hash TYPE VARCHAR(255),
    ADD COLUMN auth_revision BIGINT NOT NULL DEFAULT 0;

CREATE UNIQUE INDEX uq_session_token_hash ON session (token_hash);
CREATE INDEX idx_session_user_live ON session (user_id) WHERE revoked_at IS NULL;

CREATE TABLE auth_challenge (
    challenge_id       UUID PRIMARY KEY,
    action             VARCHAR(16) NOT NULL,
    user_id            BIGINT REFERENCES app_user (user_id),
    auth_revision      BIGINT,
    browser_hash       BYTEA,
    recipient          VARCHAR(16) NOT NULL,
    pending_password   VARCHAR(255),
    created_at         TIMESTAMPTZ NOT NULL,
    used_at            TIMESTAMPTZ,
    CONSTRAINT ck_auth_challenge_recipient CHECK (recipient ~ '^[A-Za-z0-9_]{3,16}$'),
    CONSTRAINT ck_auth_challenge_action CHECK (action IN ('REGISTER', 'CHANGE_NICKNAME', 'CHANGE_PASSWORD', 'DELETE_ACCOUNT')),
    CONSTRAINT ck_auth_challenge_owner CHECK (
        (action = 'REGISTER' AND user_id IS NULL AND auth_revision IS NULL AND browser_hash IS NOT NULL)
        OR (action <> 'REGISTER' AND user_id IS NOT NULL AND auth_revision IS NOT NULL AND browser_hash IS NULL)),
    CONSTRAINT ck_auth_challenge_change CHECK (
        pending_password IS NULL OR (action IN ('REGISTER', 'CHANGE_PASSWORD') AND used_at IS NULL))
);
CREATE INDEX idx_auth_challenge_user ON auth_challenge (user_id) WHERE used_at IS NULL AND pending_password IS NOT NULL;

CREATE TABLE auth_verification_delivery (
    delivery_id     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id         UUID NOT NULL UNIQUE REFERENCES task (task_id),
    challenge_id    UUID NOT NULL REFERENCES auth_challenge (challenge_id),
    recipient_key   VARCHAR(16) NOT NULL,
    issued_at       TIMESTAMPTZ NOT NULL,
    code_hash       BYTEA,
    attempts        INT NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    state           VARCHAR(10) NOT NULL DEFAULT 'PENDING',
    delivered_at    TIMESTAMPTZ,
    CONSTRAINT ck_auth_delivery_state CHECK (state IN ('PENDING', 'DELIVERED', 'FAILED', 'CANCELLED')),
    CONSTRAINT ck_auth_delivery_time CHECK ((state = 'DELIVERED') = (delivered_at IS NOT NULL))
);
CREATE INDEX idx_auth_delivery_challenge ON auth_verification_delivery (challenge_id, delivery_id DESC);
CREATE INDEX idx_auth_delivery_recipient ON auth_verification_delivery (recipient_key, issued_at DESC);

CREATE TABLE account_avatar (
    user_id      BIGINT PRIMARY KEY REFERENCES app_user (user_id) ON DELETE CASCADE,
    content_type VARCHAR(16) NOT NULL CHECK (content_type IN ('image/png', 'image/jpeg')),
    content      BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 2097152)
);

-- Self-service permissions only; registration does not grant buyer, seller, or admin powers.
INSERT INTO role (name, description) VALUES ('ACCOUNT_SELF_SERVICE', 'Manage own account');
INSERT INTO permission (code, description) VALUES
    ('profile.view_own', 'View own profile'),
    ('profile.edit_own', 'Edit own profile'),
    ('profile.delete_own', 'Delete own account')
ON CONFLICT (code) DO NOTHING;
INSERT INTO role_permission (role_id, permission_id)
SELECT role_id, permission_id FROM role CROSS JOIN permission
WHERE name = 'ACCOUNT_SELF_SERVICE' AND code IN ('profile.view_own', 'profile.edit_own', 'profile.delete_own');
