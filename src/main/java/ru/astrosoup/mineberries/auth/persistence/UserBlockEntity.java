package ru.astrosoup.mineberries.auth.persistence;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

/** Read-only view of account blocks used to exclude accounts whose block has not been lifted. */
@Immutable
@Entity(name = "AuthUserBlock")
@Table(name = "user_block")
class UserBlockEntity {
    @Id @Column(name = "block_id")
    Long id;
    Long userId;
    LocalDateTime liftedAt;

    protected UserBlockEntity() {}
}
