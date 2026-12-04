--liquibase formatted sql

--changeset mineberries:024-nickname-proof
ALTER TABLE auth_challenge ADD COLUMN requested_nickname VARCHAR(16),
    ADD COLUMN new_nickname_proof BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_auth_rename_proof CHECK (
        (requested_nickname IS NULL AND NOT new_nickname_proof) OR
        (action = 'CHANGE_NICKNAME' AND requested_nickname ~ '^[A-Za-z0-9_]{3,16}$' AND
            (NOT new_nickname_proof OR recipient = requested_nickname))
    );

--rollback ALTER TABLE auth_challenge DROP CONSTRAINT ck_auth_rename_proof, DROP COLUMN new_nickname_proof, DROP COLUMN requested_nickname;
