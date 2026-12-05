package ru.astrosoup.mineberries.delivery.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.*;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Status;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.support.persistence.SqlStore;

/** Stores workflow identity and transitions while retaining the PostgreSQL history trigger. */
@Repository
public class DeliveryStore extends SqlStore {
    private static final String MANAGED = """
            SELECT o.*, w.goods_price, w.fee, w.cancel_requested_at, w.delivered_point_id, w.plan, w.request_hash, w.purchase_at_pickup
            FROM delivery_order o JOIN delivery_workflow w USING (order_id)
            """;

    public Managed managed(long id, boolean lock) {
        return managed(row(MANAGED + " WHERE o.order_id = :id" + (lock ? " FOR NO KEY UPDATE OF o" : ""), "id", id));
    }

    public Retry retry(long actor, String key) {
        var r = row(MANAGED + " WHERE w.creator_id = :actor AND w.idempotency_key = :key", "actor", actor, "key", key);
        return r == null ? null : new Retry(managed(r), r.get("request_hash", byte[].class));
    }

    public long add(Route route, Status state, long buyer, Long seller, long pickup, long dropoff, BigDecimal total) {
        long id = scalar("""
                INSERT INTO delivery_order (type, status, customer_id, seller_id, pickup_point_id, dropoff_point_id, total_price)
                VALUES (:type, :status, :buyer, :seller, :pickup, :dropoff, :total) RETURNING order_id
                """, Long.class, "type", route.name(), "status", state.name(), "buyer", buyer, "seller", seller,
                "pickup", pickup, "dropoff", dropoff, "total", total);
        write("INSERT INTO order_status_history (order_id, new_status, reason) VALUES (:id, :state, 'Order created')",
                "id", id, "state", state.name());
        return id;
    }

    public void start(long id, long actor, String key, byte[] digest, BigDecimal goods, BigDecimal fee, Instant now, boolean purchaseAtPickup) {
        write("""
                INSERT INTO delivery_workflow (order_id, creator_id, idempotency_key, request_hash, goods_price, fee, next_check_at, purchase_at_pickup)
                VALUES (:id, :actor, :key, :digest, :goods, :fee, :now, :purchase)
                """, "id", id, "actor", actor, "key", key, "digest", digest, "goods", goods, "fee", fee, "now", now,
                "purchase", purchaseAtPickup);
    }

    public void line(long id, PricedLine line) {
        write("""
                INSERT INTO order_item (order_id, item_id, quantity, unit_price) VALUES (:id, :item, :quantity, :price)
                """, "id", id, "item", line.itemId(), "quantity", line.quantity(), "price", line.unitPrice());
    }

    public List<ItemAmount> manifest(long id) {
        return rows("""
                SELECT item_id, mc_material, quantity FROM order_item JOIN item USING(item_id)
                WHERE order_id = :id ORDER BY item_id
                """, "id", id).stream().map(r -> new ItemAmount(r.get("item_id", Long.class),
                r.get("mc_material", String.class), r.get("quantity", Integer.class))).toList();
    }

    public void move(long id, Status target, String reason) {
        boolean closed = target == Status.COMPLETED || target == Status.CANCELLED;
        if (write("""
                UPDATE delivery_order SET status = :state, closed_at = CASE WHEN :closed THEN CURRENT_TIMESTAMP END
                WHERE order_id = :id AND status <> :state
                """, "state", target.name(), "id", id, "closed", closed) == 1) {
            write("""
                    UPDATE order_status_history SET reason = :reason WHERE history_id = (
                        SELECT history_id FROM order_status_history WHERE order_id = :id ORDER BY history_id DESC LIMIT 1
                    )
                    """, "id", id, "reason", reason);
        }
    }

    public void paid(long id, Instant at) {
        write("UPDATE delivery_order SET paid_at = :at WHERE order_id = :id AND paid_at IS NULL",
                "id", id, "at", LocalDateTime.ofInstant(at, ZoneOffset.UTC));
    }

    public void receipt(long id) {
        write("UPDATE delivery_order SET confirmed_at = CURRENT_TIMESTAMP WHERE order_id = :id", "id", id);
    }

    public void plan(long id, Plan plan) {
        write("UPDATE delivery_workflow SET plan = :plan WHERE order_id = :id", "id", id, "plan", plan.name());
    }

    public void cancel(long id, Instant at) {
        write("""
                UPDATE delivery_workflow SET cancel_requested_at = COALESCE(cancel_requested_at,:at), next_check_at = :at
                WHERE order_id = :id
                """, "id", id, "at", at);
    }

    public void delivered(long id, long point) {
        write("UPDATE delivery_workflow SET delivered_point_id = :point WHERE order_id = :id", "id", id, "point", point);
    }

    public void checkAgain(long id, Instant at) {
        write("UPDATE delivery_workflow SET next_check_at = :at WHERE order_id = :id", "id", id, "at", at);
    }

    public List<Long> due(Instant now, int limit) {
        return rows("""
                SELECT o.order_id FROM delivery_workflow w JOIN delivery_order o USING (order_id)
                WHERE w.next_check_at <= :now AND (
                    o.status IN ('AWAITING_PAYMENT','QUEUED','DISPATCHED','ASSIGNED','IN_TRANSIT','WAITING_RECIPIENT',
                                 'RECOVERING','CANCELLING','RESTOCKING','INTAKE','SETTLING','CARGO_LOST')
                )
                ORDER BY w.next_check_at, o.order_id LIMIT :limit
                """, "now", now, "limit", limit).stream().map(r -> r.get("order_id", Long.class)).toList();
    }

    public List<UUID> collectionCancellations(int limit) {
        return rows("""
                SELECT f.task_id FROM financial_operation f JOIN delivery_order o USING (order_id)
                JOIN task t ON t.task_id = f.task_id WHERE f.kind = 'COLLECT' AND f.state = 'SUBMITTED'
                    AND o.status = 'CANCELLING' AND t.cancel_requested_at IS NULL AND t.state IN ('NEW','ACCEPTED')
                ORDER BY f.operation_id LIMIT :limit
                """, "limit", limit).stream().map(r -> r.get("task_id", UUID.class)).toList();
    }

    private static Managed managed(Tuple r) {
        if (r == null) return null;
        var plan = r.get("plan", String.class);
        return new Managed(r.get("order_id", Long.class), Route.valueOf(r.get("type", String.class)),
                Status.valueOf(r.get("status", String.class)), r.get("customer_id", Long.class), r.get("seller_id", Long.class),
                r.get("pickup_point_id", Long.class), r.get("dropoff_point_id", Long.class), r.get("total_price", BigDecimal.class),
                r.get("goods_price", BigDecimal.class), r.get("fee", BigDecimal.class), instant(r, "paid_at"),
                instant(r, "cancel_requested_at"), r.get("delivered_point_id", Long.class), plan == null ? null : Plan.valueOf(plan),
                r.get("purchase_at_pickup", Boolean.class));
    }

    /** Existing order plus the digest used to distinguish a retry from a new request. */
    public record Retry(Managed order, byte[] digest) {}
}
