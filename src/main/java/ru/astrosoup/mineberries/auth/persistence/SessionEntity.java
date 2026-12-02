package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** Database mapping for a revocable session; only the token digest is stored. */
@Entity(name = "AuthSession")
@Table(name = "session")
class SessionEntity {
    @Id @Column(name = "session_id")
    UUID id;
    long userId;
    String tokenHash;
    LocalDateTime createdAt;
    LocalDateTime expiresAt;
    LocalDateTime revokedAt;

    protected SessionEntity() {}

    SessionEntity(long userId, String tokenHash, Instant now, Instant expiresAt) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.tokenHash = tokenHash;
        this.createdAt = utc(now);
        this.expiresAt = utc(expiresAt);
    }

    // Both existing account/session timestamps are TIMESTAMP without a time zone.
    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
