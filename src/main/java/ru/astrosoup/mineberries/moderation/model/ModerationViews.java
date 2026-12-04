package ru.astrosoup.mineberries.moderation.model;

import java.time.Instant;

/** Authorized dispute, evidence and operations views. */
public final class ModerationViews {
    private ModerationViews() {}

    /** Supported claims, distinct from verified courier dispositions. */
    public enum Claim { LOST, DAMAGED }

    /** Operator workflow state. */
    public enum Status { OPEN, IN_REVIEW, RESOLVED, REJECTED }

    /** A player claim or a system case linked to an automatic refund operation. */
    public record Dispute(long disputeId, long orderId, Long openerId, Long adminId, Claim type, Status status,
                          String source, String description, String resolution, Long refundOperationId,
                          Instant createdAt, Instant closedAt) {
        public boolean open() { return status == Status.OPEN || status == Status.IN_REVIEW; }
    }

    /** Public metadata within the private scope of an authorized dispute. */
    public record Evidence(long attachmentId, String mediaType, int bytes, Instant uploadedAt) {}

    /** One operational exception with separate resolution metadata. */
    public record Incident(long incidentId, Long orderId, String type, String severity, String details, Instant createdAt,
                           Long resolvedBy, Instant resolvedAt, String resolution) {}

    /** One structured administrative or business audit entry. */
    public record Audit(long logId, Long userId, Long orderId, String level, String eventType, String message, Instant createdAt) {}

    /** Private operator inbox entry scoped to its recipient and current permissions. */
    public record Notice(long notificationId, Long incidentId, Long disputeId, String text, boolean read, Instant createdAt) {}
}
