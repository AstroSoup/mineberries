package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.DeliveryState;

/** Stores code verifiers, tracks attempts and delivery, and preserves each banker task's challenge link. */
@Repository
public class DeliveryRepository {
    @PersistenceContext
    private EntityManager entities;

    public Instant lastSent(String normalizedNickname) {
        return entities.createQuery("""
                SELECT d.issuedAt FROM AuthDelivery d WHERE d.recipientKey = :nickname ORDER BY d.issuedAt DESC
                """, Instant.class).setParameter("nickname", normalizedNickname).setMaxResults(1).getSingleResultOrNull();
    }

    public void insert(UUID challengeId, UUID taskId, String normalizedNickname, byte[] digest, Instant now) {
        // The challenge may still be queued in the persistence context; the IDENTITY
        // insert needs it, and the task row has already been inserted by TaskManager.
        entities.flush();
        entities.persist(new DeliveryEntity(challengeId, taskId, normalizedNickname, digest, now));
    }

    public Delivery current(UUID challengeId) {
        return entities.createQuery("""
                SELECT new ru.astrosoup.mineberries.auth.persistence.DeliveryRepository$Delivery(
                    d.taskId, d.codeHash, d.attempts, d.state, d.issuedAt, t.expiresAt)
                FROM AuthDelivery d JOIN AuthTaskDeadline t ON t.id = d.taskId
                WHERE d.challengeId = :id ORDER BY d.id DESC
                """, Delivery.class).setParameter("id", challengeId).setMaxResults(1).getSingleResult();
    }

    public void forgetCode(UUID taskId) {
        entities.createQuery("UPDATE AuthDelivery d SET d.codeHash = NULL WHERE d.taskId = :tid")
                .setParameter("tid", taskId).executeUpdate();
    }

    public void forgetCodes(List<UUID> challengeIds) {
        entities.createQuery("""
                UPDATE AuthDelivery d SET d.codeHash = NULL WHERE d.challengeId IN :ids AND d.codeHash IS NOT NULL
                """).setParameter("ids", challengeIds).executeUpdate();
    }

    public void recordAttempt(UUID taskId) {
        entities.createQuery("UPDATE AuthDelivery d SET d.attempts = d.attempts + 1 WHERE d.taskId = :tid")
                .setParameter("tid", taskId).executeUpdate();
    }

    public String recipient(UUID taskId) {
        return entities.createQuery("""
                SELECT c.recipient FROM AuthDelivery d JOIN AuthChallenge c ON c.id = d.challengeId WHERE d.taskId = :tid
                """, String.class).setParameter("tid", taskId).getSingleResultOrNull();
    }

    public void finish(UUID taskId, DeliveryState state, Instant deliveredAt) {
        entities.createQuery("""
                UPDATE AuthDelivery d SET d.state = :state, d.deliveredAt = :deliveredAt
                WHERE d.taskId = :tid AND d.state = PENDING
                """).setParameter("state", state).setParameter("deliveredAt", deliveredAt)
                .setParameter("tid", taskId).executeUpdate();
    }

    /**
     * Internal snapshot of the latest code issue for a challenge.
     *
     * @param taskId banker task identifier
     * @param codeHash keyed verifier, or {@code null} if the code was cleared
     * @param attempts recorded incorrect attempts for this code
     * @param state delivery state, independent of code validity
     * @param issuedAt when this code was issued
     * @param expiresAt code-entry deadline stored on the linked task
     */
    public record Delivery(UUID taskId, byte[] codeHash, int attempts, DeliveryState state, Instant issuedAt,
                           Instant expiresAt) {}
}
