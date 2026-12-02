package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.ChallengeAction;

@Repository
public class ChallengeRepository {
    @PersistenceContext
    private EntityManager entities;

    public void insert(Challenge challenge, Instant now) {
        entities.persist(new ChallengeEntity(challenge, now));
    }

    public Challenge find(UUID id) {
        // Use a projection here: the subsequent locked read must not reuse a pre-lock entity snapshot.
        return entities.createQuery("""
                SELECT new ru.astrosoup.mineberries.auth.persistence.ChallengeRepository$Challenge(
                    c.id, c.action, c.userId, c.authRevision, c.browserHash, c.recipient, c.pendingPassword,
                    c.expiresAt, c.usedAt, c.secretsClearedAt)
                FROM AuthChallenge c WHERE c.id = :id
                """, Challenge.class).setParameter("id", id).getSingleResultOrNull();
    }

    public Challenge lock(UUID id) {
        var challenge = entities.find(ChallengeEntity.class, id, LockModeType.PESSIMISTIC_WRITE);
        return challenge == null ? null : challenge.snapshot();
    }

    public void consume(UUID id, Instant now) {
        var challenge = entities.find(ChallengeEntity.class, id);
        challenge.usedAt = now;
        challenge.pendingPassword = null;
    }

    public void forgetPendingPasswords(long userId) {
        entities.createQuery("""
                UPDATE AuthChallenge c SET c.pendingPassword = NULL
                WHERE c.userId = :uid AND c.usedAt IS NULL AND c.pendingPassword IS NOT NULL
                """).setParameter("uid", userId).executeUpdate();
    }

    public void lockRecipient(String normalizedNickname) {
        // Unlike a row lock, this also serializes two first-time dispatches to the same nickname.
        entities.createNativeQuery("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:nickname, 8201))")
                .setParameter("nickname", normalizedNickname).getSingleResult();
    }

    @SuppressWarnings("unchecked") // JPA's native query result is untyped even with a scalar result class.
    public List<UUID> lockExpiredWithSecrets(Instant cutoff, int limit) {
        // Same lock as confirm/resend. Avoid waiting on requests, and don't load secret data.
        return entities.createNativeQuery("""
                SELECT challenge_id FROM auth_challenge
                WHERE expires_at <= :cutoff AND used_at IS NULL AND secrets_cleared_at IS NULL
                ORDER BY expires_at, challenge_id LIMIT :limit FOR NO KEY UPDATE SKIP LOCKED
                """, UUID.class).setParameter("cutoff", cutoff).setParameter("limit", limit).getResultList();
    }

    public void clearExpiredSecrets(List<UUID> ids, Instant now) {
        entities.createQuery("""
                UPDATE AuthChallenge c SET c.pendingPassword = NULL, c.secretsClearedAt = :now WHERE c.id IN :ids
                """).setParameter("ids", ids).setParameter("now", now).executeUpdate();
    }

    public record Challenge(UUID id, ChallengeAction action, Long userId, Long revision, byte[] browserHash,
                            String recipient, String pendingPassword, Instant expiresAt, Instant usedAt,
                            Instant secretsClearedAt) {
        @Override public String toString() { return "Challenge[" + id + "]"; }
    }
}
