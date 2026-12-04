package ru.astrosoup.mineberries.payments.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Persistent obligation and the identity of the single task authorized to execute it. */
public record FinancialOperation(long id, long orderId, long accountId, Kind kind, State state, BigDecimal amount,
                                 String nickname, UUID taskId, Long compensationId, Instant createdAt,
                                 Instant finishedAt, Instant occurredAt) {
    /** Business purpose; release and refund are mutually exclusive for one order. */
    public enum Kind { COLLECT, RELEASE, REFUND, INTAKE, COMPENSATION }

    /** Outcome of the operation, separate from the task's transport state. */
    public enum State { SUBMITTED, CONFIRMED, DECLINED, LATE, UNKNOWN }

    /** Customer-facing operation metadata, with no wire payload or nickname snapshot. */
    public record View(long operationId, long orderId, Kind kind, State state, BigDecimal amount,
                       Instant createdAt, Instant finishedAt, Instant transferredAt) {}

    public View view() { return new View(id, orderId, kind, state, amount, createdAt, finishedAt, occurredAt); }
}
