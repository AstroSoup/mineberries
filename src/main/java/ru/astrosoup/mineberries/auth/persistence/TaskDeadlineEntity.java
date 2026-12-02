package ru.astrosoup.mineberries.auth.persistence;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

/** Read-only projection of the expiry owned by the messaging module. */
@Immutable
@Entity(name = "AuthTaskDeadline")
@Table(name = "task")
class TaskDeadlineEntity {
    @Id @Column(name = "task_id")
    UUID id;
    Instant expiresAt;

    protected TaskDeadlineEntity() {}
}
