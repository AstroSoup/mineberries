package ru.astrosoup.mineberries.auth.persistence;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.DynamicUpdate;

/** Auth-related columns of an account, including its credential revision and soft-deletion state. */
@DynamicUpdate
@Entity(name = "AuthAccount")
@Table(name = "app_user")
class AccountEntity {
    @Id @Column(name = "user_id")
    Long id;
    String nickname;
    String passwordHash;
    String status;
    String avatarKey;
    LocalDateTime deletedAt;
    long authRevision;

    protected AccountEntity() {}
}
