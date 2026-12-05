package ru.astrosoup.mineberries.bots.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.bots.model.BotViews.Dispatch;
import ru.astrosoup.mineberries.bots.model.BotViews.Location;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Position;
import ru.astrosoup.mineberries.messaging.courier.model.ParcelPickupProof;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult;
import ru.astrosoup.mineberries.support.persistence.SqlStore;
import tools.jackson.databind.ObjectMapper;

/** Persists dispatch and monotone, order-scoped observations after broker deduplication. */
@Repository
public class DispatchStore extends SqlStore {
    private final ObjectMapper json;

    DispatchStore(ObjectMapper json) { this.json = json; }

    public void serializeNewDispatch() { serialize("courier-dispatch", 14001L); }

    public long active(boolean unassignedOnly) {
        return scalar("SELECT count(*) FROM courier_dispatch WHERE terminal_at IS NULL"
                + (unassignedOnly ? " AND courier_id IS NULL" : ""), Long.class);
    }

    public void add(long order, UUID task, Instant now) {
        write("INSERT INTO courier_dispatch (order_id, message_id, started_at) VALUES (:id, :task, :now)",
                "id", order, "task", task, "now", now);
    }

    public Dispatch byOrder(long id) { return dispatch(row("SELECT * FROM courier_dispatch WHERE order_id = :id", "id", id)); }

    public Dispatch lockTask(UUID task) {
        return dispatch(row("SELECT * FROM courier_dispatch WHERE message_id = :task FOR UPDATE", "task", task));
    }

    public boolean alreadyWorking(long courier, long order) {
        return scalar("""
                SELECT EXISTS (SELECT 1 FROM courier_dispatch WHERE courier_id = :courier
                    AND order_id <> :orderId AND terminal_at IS NULL)
                """, Boolean.class, "courier", courier, "orderId", order);
    }

    public void assigned(UUID task, String nickname, Long courier, Instant at, boolean inconsistent) {
        write("""
                UPDATE courier_dispatch SET assigned_name = COALESCE(assigned_name, :name), courier_id = COALESCE(courier_id,:id),
                    accepted_at = COALESCE(accepted_at,:at), inconsistent = inconsistent OR :bad WHERE message_id = :task
                """, "task", task, "name", nickname, "id", courier, "at", at, "bad", inconsistent);
    }

    /** The column is from this enum exclusively, not from an untrusted stage string. */
    public enum Milestone {
        PICKUP("picked_up_at"), BLOCKED("blocked_at"), DEATH("death_at");
        private final String column;
        Milestone(String column) { this.column = column; }
    }

    public boolean mark(UUID task, Milestone milestone, Instant at) {
        return write("UPDATE courier_dispatch SET " + milestone.column + " = :at WHERE message_id = :task AND "
                + milestone.column + " IS NULL", "task", task, "at", at) > 0;
    }

    public void pickupProof(UUID task, ParcelPickupProof proof) {
        write("""
                UPDATE courier_dispatch SET pickup_proof = CAST(:proof AS jsonb), picked_up_at = COALESCE(picked_up_at, :at)
                WHERE message_id = :task AND pickup_proof IS NULL
                """, "proof", json.writeValueAsString(proof), "at", proof.observedAt(), "task", task);
    }

    public void position(UUID task, Position position, Instant at) {
        var encoded = json.writeValueAsString(position);
        write("""
                UPDATE courier_dispatch SET last_position = CAST(:pos AS jsonb), position_at = :at
                WHERE message_id = :task AND (position_at IS NULL OR position_at < :at)
                """, "pos", encoded, "at", at, "task", task);
        write("""
                UPDATE courier c SET last_position = CAST(:pos AS jsonb), position_at = :at FROM courier_dispatch d
                WHERE d.message_id = :task AND d.courier_id = c.courier_id AND NOT d.inconsistent
                AND (c.position_at IS NULL OR c.position_at < :at)
                """, "pos", encoded, "at", at, "task", task);
    }

    public void finish(UUID task, Instant now, ParcelTransportResult result, boolean inconsistent) {
        write("""
                UPDATE courier_dispatch SET terminal_at = :now, report = CAST(:report AS jsonb),
                    inconsistent = inconsistent OR :bad WHERE message_id = :task
                """, "task", task, "now", now, "report", result == null ? null : json.writeValueAsString(result), "bad", inconsistent);
    }

    public List<UUID> cancellations(int limit) {
        return rows("""
                SELECT d.message_id FROM courier_dispatch d JOIN delivery_order o USING (order_id)
                JOIN task t ON t.task_id = d.message_id WHERE o.status = 'CANCELLING' AND d.terminal_at IS NULL
                    AND t.cancel_requested_at IS NULL AND t.state IN ('NEW','ACCEPTED')
                ORDER BY d.order_id LIMIT :limit
                """, "limit", limit).stream().map(r -> r.get("message_id", UUID.class)).toList();
    }

    private Dispatch dispatch(Tuple r) {
        if (r == null) return null;
        var position = r.get("last_position");
        var report = r.get("report");
        var pickup = r.get("pickup_proof");
        return new Dispatch(r.get("message_id", UUID.class), r.get("order_id", Long.class),
                r.get("assigned_name", String.class), instant(r, "started_at"), instant(r, "accepted_at"),
                instant(r, "picked_up_at"), instant(r, "blocked_at"), instant(r, "death_at"),
                position == null ? null : new Location(json.readValue(position.toString(), Position.class), instant(r, "position_at")),
                instant(r, "terminal_at"), report == null ? null : json.readValue(report.toString(), ParcelTransportResult.class),
                r.get("inconsistent", Boolean.class),
                pickup == null ? null : json.readValue(pickup.toString(), ParcelPickupProof.class));
    }
}
