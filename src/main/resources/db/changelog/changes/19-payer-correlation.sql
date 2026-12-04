--liquibase formatted sql

--changeset mineberries:026-payer-correlation
-- A packet from Minecraft identifies a nickname, even if a different application account has since claimed it.
CREATE UNIQUE INDEX uq_collect_live_nickname ON financial_operation (lower(expected_nickname))
    WHERE kind = 'COLLECT' AND state IN ('SUBMITTED','UNKNOWN');

--rollback DROP INDEX uq_collect_live_nickname;
