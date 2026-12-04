package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;

import static ru.astrosoup.mineberries.auth.persistence.SessionEntity.utc;

/**
 * Looks up active accounts, checks self-service permissions, and persists credential changes.
 * The application layer uses pessimistic account locks to serialize changes to the same account.
 */
@Repository
public class AccountRepository {
    static final String ACTIVE = """
            u.deletedAt IS NULL AND u.status = 'ACTIVE' AND NOT EXISTS
            (SELECT 1 FROM AuthUserBlock b WHERE b.userId = u.id AND b.liftedAt IS NULL)
            """;

    @PersistenceContext
    private EntityManager entities;

    public Account loginAccount(String nickname) {
        var account = entities.createQuery("""
                SELECT u FROM AuthAccount u WHERE lower(u.nickname) = lower(:nickname) AND
                """ + ACTIVE, AccountEntity.class).setParameter("nickname", nickname)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResultOrNull();
        return snapshot(account);
    }

    public Account sessionAccount(SessionIdentity session, Instant now, boolean lock) {
        var query = entities.createQuery("""
                SELECT u FROM AuthAccount u WHERE u.id = :uid AND EXISTS (
                    SELECT 1 FROM AuthSession s WHERE s.id = :sid AND s.userId = u.id AND
                """ + SessionRepository.LIVE_SESSION + ") AND " + ACTIVE, AccountEntity.class)
                .setParameter("uid", session.userId()).setParameter("sid", session.sessionId())
                .setParameter("now", utc(now));
        if (lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return snapshot(query.getSingleResultOrNull());
    }

    public boolean permitted(long userId, String permission) {
        // The authorization catalog is shared data; this module does not manage its lifecycle.
        return (Boolean) entities.createNativeQuery("""
                SELECT EXISTS (SELECT 1 FROM user_role
                    JOIN role_permission USING (role_id) JOIN permission USING (permission_id)
                    WHERE user_id = :userId AND code = :permission)
                """, Boolean.class).setParameter("userId", userId).setParameter("permission", permission)
                .getSingleResult();
    }

    public boolean nicknameTaken(String nickname, Long except) {
        var query = entities.createQuery("""
                SELECT u.id FROM AuthAccount u WHERE u.deletedAt IS NULL
                    AND lower(u.nickname) = lower(:nickname)
                """ + (except == null ? "" : " AND u.id <> :except"), Long.class)
                .setParameter("nickname", nickname);
        if (except != null) query.setParameter("except", except);
        return !query.setMaxResults(1).getResultList().isEmpty();
    }

    public Long register(String nickname, String passwordHash) {
        // Use PostgreSQL's partial unique index to treat a concurrent claim as a conflict
        // without using the failed-insert transaction to continue registration.
        var id = (Long) entities.createNativeQuery("""
                INSERT INTO app_user (nickname, password_hash) VALUES (:nickname, :passwordHash)
                ON CONFLICT (lower(nickname)) WHERE deleted_at IS NULL DO NOTHING RETURNING user_id
                """, Long.class).setParameter("nickname", nickname).setParameter("passwordHash", passwordHash)
                .getSingleResultOrNull();
        if (id != null && entities.createNativeQuery("""
                INSERT INTO user_role (user_id, role_id)
                SELECT :userId, role_id FROM role WHERE name IN ('ACCOUNT_SELF_SERVICE', 'BUYER', 'SELLER')
                """).setParameter("userId", id).executeUpdate() != 3) {
            throw new IllegalStateException("Default account roles are missing");
        }
        return id;
    }

    public void changeNickname(long userId, String nickname) {
        var account = entities.find(AccountEntity.class, userId);
        account.nickname = nickname;
        account.authRevision++;
    }

    public void changePassword(long userId, String passwordHash) {
        var account = entities.find(AccountEntity.class, userId);
        account.passwordHash = passwordHash;
        account.authRevision++;
    }

    public void markDeleted(long userId, Instant now) {
        var account = entities.find(AccountEntity.class, userId);
        account.status = "DELETED";
        account.deletedAt = utc(now);
        account.passwordHash = "!";
        account.avatarKey = null;
        account.authRevision++;
    }

    private static Account snapshot(AccountEntity account) {
        return account == null ? null : new Account(account.id, account.nickname, account.passwordHash, account.authRevision);
    }

    /**
     * Internal snapshot of an account's credentials and revision, not a REST response.
     *
     * @param id account identifier
     * @param nickname current Minecraft nickname
     * @param passwordHash stored platform password hash
     * @param revision credential revision used to detect stale challenges
     */
    public record Account(long id, String nickname, String passwordHash, long revision) {
        @Override public String toString() { return "Account[" + id + "]"; }
    }
}
