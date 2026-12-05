package ru.astrosoup.mineberries.moderation.persistence;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.Avatar;
import ru.astrosoup.mineberries.moderation.model.ModerationViews.*;
import ru.astrosoup.mineberries.support.persistence.SqlStore;

/** Stores case status and private evidence in the same PostgreSQL transaction as its audit. */
@Repository
public class DisputeStore extends SqlStore {
    public long orderId(long dispute) {
        var id = scalar("SELECT order_id FROM dispute WHERE dispute_id = :id", Long.class, "id", dispute);
        if (id == null) throw ru.astrosoup.mineberries.support.web.ApiProblem.missing();
        return id;
    }

    public Dispute get(long id, boolean lock) {
        return dispute(row("SELECT * FROM dispute WHERE dispute_id = :id" + (lock ? " FOR NO KEY UPDATE" : ""), "id", id));
    }

    public boolean held(long order) {
        return scalar("SELECT EXISTS (SELECT 1 FROM dispute WHERE order_id = :orderId AND status IN ('OPEN','IN_REVIEW'))",
                Boolean.class, "orderId", order);
    }

    public boolean hasClaim(long order, long opener) {
        return scalar("""
                SELECT EXISTS (SELECT 1 FROM dispute WHERE order_id = :orderId AND opener_id = :opener
                    AND status IN ('OPEN','IN_REVIEW'))
                """, Boolean.class, "orderId", order, "opener", opener);
    }

    public long open(long order, long opener, Claim type, String description) {
        return scalar("""
                INSERT INTO dispute (order_id, opener_id, type, description)
                VALUES (:orderId, :actor, :type, :description) RETURNING dispute_id
                """, Long.class, "orderId", order, "actor", opener, "type", type.name(), "description", description);
    }

    public Long systemLoss(long order, long operation) {
        return scalar("""
                INSERT INTO dispute (order_id, type, description, status, resolution, source, closed_at, refund_operation_id)
                VALUES (:orderId, 'LOST', 'Courier verified complete and irrecoverable cargo loss', 'RESOLVED',
                    'Standard loss refund authorized', 'SYSTEM_LOSS', CURRENT_TIMESTAMP, :operation)
                ON CONFLICT (order_id) WHERE source = 'SYSTEM_LOSS' DO NOTHING RETURNING dispute_id
                """, Long.class, "orderId", order, "operation", operation);
    }

    public Long adminLoss(long order, long actor, String reason) {
        return scalar("""
                INSERT INTO dispute (order_id, type, description, status, resolution, source, closed_at, admin_id)
                VALUES (:orderId, 'LOST', 'Operator awarded compensation after verified cargo loss', 'RESOLVED',
                    :reason, 'ADMIN_LOSS', CURRENT_TIMESTAMP, :actor)
                ON CONFLICT (order_id) WHERE source = 'ADMIN_LOSS' DO NOTHING RETURNING dispute_id
                """, Long.class, "orderId", order, "actor", actor, "reason", reason);
    }

    public List<Dispute> list(Long order, Status status, long before, int limit) {
        return rows("""
                SELECT * FROM dispute WHERE dispute_id < :before
                    AND (CAST(:orderId AS bigint) IS NULL OR order_id = :orderId)
                    AND (CAST(:status AS varchar) IS NULL OR status = :status)
                ORDER BY dispute_id DESC LIMIT :limit
                """, "orderId", order, "status", status == null ? null : status.name(), "before", before, "limit", limit)
                .stream().map(DisputeStore::dispute).toList();
    }

    public void take(long id, long actor) {
        write("UPDATE dispute SET status = 'IN_REVIEW', admin_id = :actor WHERE dispute_id = :id", "id", id, "actor", actor);
    }

    public void close(long id, Status status, String reason) {
        write("UPDATE dispute SET status = :status, resolution = :reason, closed_at = CURRENT_TIMESTAMP WHERE dispute_id = :id",
                "id", id, "status", status.name(), "reason", reason);
    }

    public long award(long id, long actor, long recipient, BigDecimal amount) {
        return scalar("""
                INSERT INTO compensation (dispute_id, recipient_id, admin_id, amount)
                VALUES (:id, :recipient, :actor, :amount) RETURNING compensation_id
                """, Long.class, "id", id, "actor", actor, "recipient", recipient, "amount", amount);
    }

    public List<Evidence> evidence(long dispute) {
        return rows("""
                SELECT attachment_id, mime_type, octet_length(content) AS size, uploaded_at
                FROM dispute_attachment WHERE dispute_id = :id AND content IS NOT NULL ORDER BY attachment_id
                """, "id", dispute).stream().map(r -> new Evidence(r.get("attachment_id", Long.class), r.get("mime_type", String.class),
                r.get("size", Integer.class), instant(r, "uploaded_at"))).toList();
    }

    public Avatar image(long dispute, long attachment) {
        var r = row("""
                SELECT mime_type, content FROM dispute_attachment WHERE dispute_id = :id
                    AND attachment_id = :file AND content IS NOT NULL
                """, "id", dispute, "file", attachment);
        return r == null ? null : new Avatar(r.get("mime_type", String.class), r.get("content", byte[].class));
    }

    public long attach(long dispute, Avatar image) {
        return scalar("""
                INSERT INTO dispute_attachment (dispute_id, file_key, mime_type, content)
                VALUES (:id, :key, :type, :image) RETURNING attachment_id
                """, Long.class, "id", dispute, "key", UUID.randomUUID().toString(),
                "type", image.contentType(), "image", image.content());
    }

    private static Dispute dispute(Tuple r) {
        return r == null ? null : new Dispute(r.get("dispute_id", Long.class), r.get("order_id", Long.class),
                r.get("opener_id", Long.class), r.get("admin_id", Long.class), Claim.valueOf(r.get("type", String.class)),
                Status.valueOf(r.get("status", String.class)), r.get("source", String.class), r.get("description", String.class),
                r.get("resolution", String.class), r.get("refund_operation_id", Long.class), instant(r, "created_at"), instant(r, "closed_at"));
    }
}
