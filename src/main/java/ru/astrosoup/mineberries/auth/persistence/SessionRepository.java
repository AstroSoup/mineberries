package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;

import static ru.astrosoup.mineberries.auth.persistence.SessionEntity.utc;

/** Finds live sessions for active accounts and persists individual or account-wide revocation. */
@Repository
public class SessionRepository {
    static final String LIVE_SESSION = "s.revokedAt IS NULL AND s.expiresAt > :now";

    @PersistenceContext
    private EntityManager entities;

    public SessionIdentity authenticate(String digest, Instant now) {
        return entities.createQuery("""
                SELECT new ru.astrosoup.mineberries.auth.model.SessionIdentity(s.id, s.userId)
                FROM AuthSession s WHERE s.tokenHash = :digest AND
                """ + LIVE_SESSION + """
                 AND EXISTS (SELECT 1 FROM AuthAccount u WHERE u.id = s.userId AND
                """ + AccountRepository.ACTIVE + ")", SessionIdentity.class)
                .setParameter("digest", digest).setParameter("now", utc(now)).getSingleResultOrNull();
    }

    public Instant expiry(UUID sessionId) {
        return entities.createQuery("SELECT s.expiresAt FROM AuthSession s WHERE s.id = :id", LocalDateTime.class)
                .setParameter("id", sessionId).getSingleResult().toInstant(ZoneOffset.UTC);
    }

    public void insert(long userId, String digest, Instant now, Instant expiresAt) {
        entities.persist(new SessionEntity(userId, digest, now, expiresAt));
    }

    public void revoke(String digest, Instant now) {
        entities.createQuery("""
                UPDATE AuthSession s SET s.revokedAt = :now WHERE s.tokenHash = :digest AND s.revokedAt IS NULL
                """).setParameter("now", utc(now)).setParameter("digest", digest).executeUpdate();
    }

    public void revokeAll(long userId, Instant now) {
        entities.createQuery("""
                UPDATE AuthSession s SET s.revokedAt = :now WHERE s.userId = :uid AND s.revokedAt IS NULL
                """).setParameter("now", utc(now)).setParameter("uid", userId).executeUpdate();
    }
}
