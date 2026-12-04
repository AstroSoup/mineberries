package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import ru.astrosoup.mineberries.auth.model.DeliveryState;

/** Links one code issue to its banker task and records attempts and delivery state. */
@Entity(name = "AuthDelivery")
@Table(name = "auth_verification_delivery")
class DeliveryEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "delivery_id")
    Long id;
    UUID taskId;
    UUID challengeId;
    String recipientKey;
    Instant issuedAt;
    Instant expiresAt;
    byte[] codeHash;
    int attempts;
    @Enumerated(EnumType.STRING)
    DeliveryState state;
    Instant deliveredAt;

    protected DeliveryEntity() {}

    DeliveryEntity(UUID challengeId, UUID taskId, String recipientKey, byte[] codeHash, Instant issuedAt, Instant expiresAt) {
        this.challengeId = challengeId;
        this.taskId = taskId;
        this.recipientKey = recipientKey;
        this.codeHash = codeHash;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
        this.state = DeliveryState.PENDING;
    }
}
