package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.DynamicUpdate;
import ru.astrosoup.mineberries.auth.model.ChallengeAction;

/** Stores a requested account change, its owner binding, and its independent challenge deadline. */
@DynamicUpdate
@Entity(name = "AuthChallenge")
@Table(name = "auth_challenge")
class ChallengeEntity {
    @Id @Column(name = "challenge_id")
    UUID id;
    @Enumerated(EnumType.STRING)
    ChallengeAction action;
    Long userId;
    Long authRevision;
    byte[] browserHash;
    String recipient;
    String requestedNickname;
    boolean newNicknameProof;
    String pendingPassword;
    Instant createdAt;
    Instant expiresAt;
    Instant secretsClearedAt;
    Instant usedAt;

    protected ChallengeEntity() {}

    ChallengeEntity(ChallengeRepository.Challenge challenge, Instant now) {
        id = challenge.id();
        action = challenge.action();
        userId = challenge.userId();
        authRevision = challenge.revision();
        browserHash = challenge.browserHash();
        recipient = challenge.recipient();
        requestedNickname = challenge.requestedNickname();
        newNicknameProof = challenge.newNicknameProof();
        pendingPassword = challenge.pendingPassword();
        createdAt = now;
        expiresAt = challenge.expiresAt();
    }

    ChallengeRepository.Challenge snapshot() {
        return new ChallengeRepository.Challenge(id, action, userId, authRevision, browserHash, recipient,
                pendingPassword, expiresAt, usedAt, secretsClearedAt, requestedNickname, newNicknameProof);
    }
}
