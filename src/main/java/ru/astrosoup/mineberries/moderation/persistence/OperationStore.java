package ru.astrosoup.mineberries.moderation.persistence;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.moderation.model.ModerationViews.*;
import ru.astrosoup.mineberries.support.persistence.SqlStore;

/** JPA writes for the operations journal, incidents, and per-admin notifications. */
@Repository
public class OperationStore extends SqlStore {
    public void audit(Long actor, Long order, String level, String event, String message) {
        write("""
                INSERT INTO system_log (user_id, order_id, level, event_type, message)
                VALUES (:actor, :orderId, :level, :event, :message)
                """, "actor", actor, "orderId", order, "level", level, "event", event, "message", message);
    }

    public long incident(Long order, String type, String severity, String details) {
        return scalar("""
                INSERT INTO incident (order_id, type, severity, details) VALUES (:orderId, :type, :severity, :details)
                RETURNING incident_id
                """, Long.class, "orderId", order, "type", type, "severity", severity, "details", details);
    }

    public void notifyAdmins(String permission, Long incident, Long dispute, String text) {
        write("""
                INSERT INTO admin_notification (admin_id, incident_id, dispute_id, text)
                SELECT u.user_id, :incident, :dispute, :text FROM app_user u
                WHERE u.status = 'ACTIVE' AND NOT EXISTS (
                    SELECT 1 FROM user_block b WHERE b.user_id = u.user_id AND b.lifted_at IS NULL
                ) AND EXISTS (
                    SELECT 1 FROM user_role ur JOIN role_permission rp USING (role_id)
                    JOIN permission p USING (permission_id) WHERE ur.user_id = u.user_id AND p.code = :permission
                )
                """, "incident", incident, "dispute", dispute, "text", text, "permission", permission);
    }

    public List<Incident> incidents(LocalDateTime start, LocalDateTime end, long before, int limit, boolean unresolved) {
        return rows("""
                SELECT * FROM incident WHERE created_at >= :start AND created_at < :end AND incident_id < :before
                    AND (NOT :unresolved OR resolved_at IS NULL)
                ORDER BY incident_id DESC LIMIT :limit
                """, "start", start, "end", end, "before", before, "limit", limit, "unresolved", unresolved)
                .stream().map(r -> new Incident(r.get("incident_id", Long.class), r.get("order_id", Long.class),
                        r.get("type", String.class), r.get("severity", String.class), r.get("details", String.class), instant(r, "created_at"),
                        r.get("resolved_by", Long.class), instant(r, "resolved_at"), r.get("resolution", String.class))).toList();
    }

    public boolean resolve(long id, long actor, String reason) {
        return write("""
                UPDATE incident SET resolved_by = :actor, resolution = :reason, resolved_at = CURRENT_TIMESTAMP
                WHERE incident_id = :id AND resolved_at IS NULL
                """, "id", id, "actor", actor, "reason", reason) > 0;
    }

    public List<Audit> logs(LocalDateTime start, LocalDateTime end, long before, int limit, Long order) {
        return rows("""
                SELECT * FROM system_log WHERE created_at >= :start AND created_at < :end AND log_id < :before
                    AND (CAST(:orderId AS bigint) IS NULL OR order_id = :orderId)
                ORDER BY log_id DESC LIMIT :limit
                """, "start", start, "end", end, "before", before, "limit", limit, "orderId", order)
                .stream().map(r -> new Audit(r.get("log_id", Long.class), r.get("user_id", Long.class),
                        r.get("order_id", Long.class), r.get("level", String.class), r.get("event_type", String.class),
                        r.get("message", String.class), instant(r, "created_at"))).toList();
    }

    public List<Notice> notices(long admin, long before, int limit, boolean incidents, boolean disputes) {
        return rows("""
                SELECT * FROM admin_notification WHERE admin_id = :admin AND notification_id < :before
                    AND (:incidents OR incident_id IS NULL) AND (:disputes OR dispute_id IS NULL)
                ORDER BY notification_id DESC LIMIT :limit
                """, "admin", admin, "before", before, "limit", limit, "incidents", incidents, "disputes", disputes)
                .stream().map(r -> new Notice(r.get("notification_id", Long.class), r.get("incident_id", Long.class),
                        r.get("dispute_id", Long.class), r.get("text", String.class), r.get("is_read", Boolean.class),
                        instant(r, "created_at"))).toList();
    }

    public boolean markRead(long admin, long id, boolean incidents, boolean disputes) {
        return write("""
                UPDATE admin_notification SET is_read = TRUE WHERE admin_id = :admin AND notification_id = :id
                    AND (:incidents OR incident_id IS NULL) AND (:disputes OR dispute_id IS NULL)
                """, "admin", admin, "id", id, "incidents", incidents, "disputes", disputes) > 0;
    }
}
