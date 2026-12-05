package ru.astrosoup.mineberries.warehouse.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.support.persistence.Points;
import ru.astrosoup.mineberries.support.persistence.SqlStore;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.WorkKind;

/** JPA access to the stock ledger, exclusive parcel allocations, and inventory reports. */
@Repository
public class WarehouseStore extends SqlStore {
    private static final String SITES = """
            SELECT w.*, p.world, p.x, p.y, p.z,
                w.quarantine_slots + COALESCE((
                    SELECT sum((s.quantity::bigint + i.stack_size - 1) / i.stack_size)
                    FROM stock_item s JOIN item i USING (item_id) WHERE s.warehouse_id = w.warehouse_id
                ),0) + COALESCE((
                    SELECT sum(CASE WHEN r.inbound AND r.state = 'HELD' THEN r.slots ELSE r.return_slots END)
                    FROM warehouse_reservation r WHERE r.warehouse_id = w.warehouse_id
                ),0) AS occupied
            FROM warehouse w JOIN point p USING (point_id)
            """;
    private static final String STOCK = """
            SELECT s.*, i.mc_material, i.stack_size FROM stock_item s JOIN item i USING (item_id)
            WHERE s.warehouse_id = :warehouse
            """;

    public WarehouseViews.Site site(long id, boolean lock) {
        if (lock) {
            // Read aggregates in a new statement after waiting for the warehouse lock.
            if (scalar("SELECT warehouse_id FROM warehouse WHERE warehouse_id = :id FOR UPDATE", Long.class, "id", id) == null)
                return null;
        }
        return site(row(SITES + " WHERE w.warehouse_id = :id", "id", id));
    }

    public List<WarehouseViews.Site> sites() {
        return rows(SITES + " ORDER BY w.warehouse_id").stream().map(WarehouseStore::site).toList();
    }

    public List<Long> activeIds(boolean dueOnly) {
        return rows("SELECT warehouse_id FROM warehouse WHERE is_active" + (dueOnly ? " AND inventory_due" : "")
                + " ORDER BY warehouse_id").stream().map(r -> r.get("warehouse_id", Long.class)).toList();
    }

    public long addSite(String name, long point, int capacity) {
        return scalar("INSERT INTO warehouse (name, point_id, capacity) VALUES (:name, :point, :capacity) RETURNING warehouse_id",
                Long.class, "name", name, "point", point, "capacity", capacity);
    }

    public void editSite(long id, String name, int capacity, boolean active) {
        write("""
                UPDATE warehouse SET name = :name, capacity = :capacity, is_active = :active WHERE warehouse_id = :id
                """, "id", id, "name", name, "capacity", capacity, "active", active);
    }

    public List<WarehouseViews.Stock> stock(long warehouse) {
        return rows(STOCK + " ORDER BY s.item_id", "warehouse", warehouse).stream().map(WarehouseStore::stock).toList();
    }

    public WarehouseViews.Stock stock(long warehouse, long id) {
        return stock(row(STOCK + " AND s.item_id = :item", "warehouse", warehouse, "item", id));
    }

    public void setStock(long warehouse, long item, int amount) {
        write("""
            INSERT INTO stock_item (warehouse_id, item_id, quantity, max_quantity)
            VALUES (:warehouse, :item, :amount, 2147483647)
            ON CONFLICT (warehouse_id, item_id) DO UPDATE SET quantity = EXCLUDED.quantity, max_quantity = EXCLUDED.max_quantity,
                quarantined = FALSE, updated_at = CURRENT_TIMESTAMP
            """, "warehouse", warehouse, "item", item, "amount", amount);
    }

    public void addStock(long warehouse, long item, int amount) {
        write("""
                INSERT INTO stock_item (warehouse_id, item_id, quantity, max_quantity)
                VALUES (:warehouse, :item, :amount, 2147483647)
                ON CONFLICT (warehouse_id, item_id) DO UPDATE SET quantity = stock_item.quantity + EXCLUDED.quantity,
                    max_quantity = EXCLUDED.max_quantity,
                    updated_at = CURRENT_TIMESTAMP
                """, "warehouse", warehouse, "item", item, "amount", amount);
    }

    public void reserveStock(long warehouse, long item, int amount) {
        write("UPDATE stock_item SET reserved_quantity = reserved_quantity + :amount WHERE warehouse_id = :warehouse AND item_id = :item",
                "warehouse", warehouse, "item", item, "amount", amount);
    }

    public void debitAndRelease(long warehouse, long item, int loaded, int reserved) {
        write("""
                UPDATE stock_item SET quantity = quantity - :loaded, reserved_quantity = reserved_quantity - :reserved,
                    updated_at = CURRENT_TIMESTAMP WHERE warehouse_id = :warehouse AND item_id = :item
                """, "loaded", loaded, "reserved", reserved, "warehouse", warehouse, "item", item);
    }

    public void holdStock(long warehouse, long item) {
        write("UPDATE stock_item SET quarantined = TRUE WHERE warehouse_id = :warehouse AND item_id = :item",
                "warehouse", warehouse, "item", item);
    }

    public void changed(long warehouse, int quarantine) {
        write("""
                UPDATE warehouse SET inventory_due = TRUE, revision = revision + 1,
                    quarantine_slots = quarantine_slots + :quarantine WHERE warehouse_id = :id
                """, "id", warehouse, "quarantine", quarantine);
    }

    public void due(long warehouse, boolean due) {
        write("UPDATE warehouse SET inventory_due = :due WHERE warehouse_id = :id", "id", warehouse, "due", due);
    }

    public void adjustQuarantine(long warehouse, long slots) {
        write("""
                UPDATE warehouse SET quarantine_slots = :slots, revision = revision + 1, inventory_due = TRUE
                WHERE warehouse_id = :id
                """, "id", warehouse, "slots", slots);
    }

    public void hold(long order, long warehouse, boolean inbound, int slots) {
        write("""
                INSERT INTO warehouse_reservation (order_id, warehouse_id, inbound, slots) VALUES (:orderId,:warehouse,:inbound,:slots)
                """, "orderId", order, "warehouse", warehouse, "inbound", inbound, "slots", slots);
    }

    public WarehouseViews.Reservation reservation(long order) {
        var r = row("SELECT * FROM warehouse_reservation WHERE order_id = :id", "id", order);
        return r == null ? null : new WarehouseViews.Reservation(order, r.get("warehouse_id", Long.class),
                r.get("inbound", Boolean.class), r.get("slots", Integer.class), r.get("state", String.class));
    }

    public void reservationState(long order, String state) {
        write("UPDATE warehouse_reservation SET state = :state WHERE order_id = :id AND state = 'HELD'",
                "state", state, "id", order);
    }

    public void returnSpace(long order, int slots) {
        write("UPDATE warehouse_reservation SET return_slots = :slots WHERE order_id = :id", "slots", slots, "id", order);
    }

    public void shortfall(long order, long item, int quantity) {
        write("""
                INSERT INTO warehouse_shortfall (order_id, item_id, quantity) VALUES (:id, :item, :quantity)
                """, "id", order, "item", item, "quantity", quantity);
    }

    public void intakeLine(long order, long item, int accepted, BigDecimal price) {
        write("""
                INSERT INTO warehouse_intake_line (order_id, item_id, accepted_quantity, unit_price)
                VALUES (:id, :item, :quantity, :price)
                """, "id", order, "item", item, "quantity", accepted, "price", price);
    }

    public boolean lease(long order, long point) {
        return write("""
                INSERT INTO warehouse_parcel (order_id, point_id) VALUES (:id, :point) ON CONFLICT DO NOTHING
                """, "id", order, "point", point) > 0;
    }

    public WorldPoint parcel(long order) {
        return Points.point(row("""
                SELECT p.* FROM warehouse_parcel w JOIN point p USING (point_id)
                WHERE w.order_id = :id AND w.cleared_at IS NULL
                """, "id", order));
    }

    public void clear(long order, Instant now) {
        write("UPDATE warehouse_parcel SET cleared_at = :now WHERE order_id = :id AND cleared_at IS NULL",
                "now", now, "id", order);
    }

    public void submit(long order, WorkKind kind, UUID task) {
        write("INSERT INTO warehouse_work (order_id, kind, message_id) VALUES (:id, :kind, :task)",
                "id", order, "kind", kind.name(), "task", task);
    }

    public WarehouseViews.Work work(long order, WorkKind kind) {
        return work(row("SELECT * FROM warehouse_work WHERE order_id = :id AND kind = :kind",
                "id", order, "kind", kind.name()));
    }

    public boolean stockInFlight(long warehouse) {
        return scalar("""
                SELECT EXISTS (SELECT 1 FROM warehouse_work w JOIN warehouse_reservation r USING (order_id)
                    WHERE r.warehouse_id = :warehouse AND w.state = 'SUBMITTED'
                      AND w.kind IN ('LOAD', 'INTAKE', 'RESTOCK'))
                """, Boolean.class, "warehouse", warehouse);
    }

    public boolean purchaseAtPickup(long order) {
        return Boolean.TRUE.equals(scalar("SELECT purchase_at_pickup FROM delivery_workflow WHERE order_id = :id",
                Boolean.class, "id", order));
    }

    public List<WarehouseViews.Work> works(long order) {
        return rows("SELECT * FROM warehouse_work WHERE order_id = :id ORDER BY kind", "id", order)
                .stream().map(WarehouseStore::work).toList();
    }

    public WarehouseViews.Work lockWork(UUID task) {
        return work(row("SELECT * FROM warehouse_work WHERE message_id = :task FOR UPDATE", "task", task));
    }

    public void finish(UUID task, String state, String report) {
        write("UPDATE warehouse_work SET state = :state, report = CAST(:report AS jsonb) WHERE message_id = :task",
                "state", state, "report", report, "task", task);
    }

    public WarehouseViews.Inventory running(long warehouse) {
        return inventory(row("SELECT * FROM inventory_check WHERE warehouse_id = :id AND status = 'RUNNING'", "id", warehouse));
    }

    public long startInventory(long warehouse, long revision, UUID task) {
        return scalar("""
                INSERT INTO inventory_check (warehouse_id, stock_revision, message_id)
                VALUES (:id, :revision, :task) RETURNING check_id
                """, Long.class, "id", warehouse, "revision", revision, "task", task);
    }

    public WarehouseViews.Inventory lockInventory(UUID task) {
        return inventory(row("SELECT * FROM inventory_check WHERE message_id = :task FOR UPDATE", "task", task));
    }

    public List<WarehouseViews.Inventory> inventories(long warehouse, int limit) {
        return rows("""
                SELECT * FROM inventory_check WHERE warehouse_id = :id ORDER BY check_id DESC LIMIT :limit
                """, "id", warehouse, "limit", limit).stream().map(WarehouseStore::inventory).toList();
    }

    public void finishInventory(long id, boolean failed, boolean stale, String report) {
        write("""
                UPDATE inventory_check SET status = :status, stale = :stale,
                    report = CAST(:report AS jsonb), finished_at = CURRENT_TIMESTAMP WHERE check_id = :id
                """, "id", id, "status", failed ? "FAILED" : "FINISHED", "stale", stale, "report", report);
    }

    public void discrepancy(long check, Long item, String material, int expected, int actual) {
        write("""
                INSERT INTO inventory_discrepancy (check_id, item_id, material, expected_qty, actual_qty)
                VALUES (:id, :item, :material, :expected, :actual)
                """, "id", check, "item", item, "material", material, "expected", expected, "actual", actual);
    }

    public boolean ownsCheck(long warehouse, long id) {
        return scalar("SELECT EXISTS (SELECT 1 FROM inventory_check WHERE warehouse_id = :warehouse AND check_id = :id)",
                Boolean.class, "warehouse", warehouse, "id", id);
    }

    public List<WarehouseViews.Discrepancy> differences(long check, int offset, int limit) {
        return rows("""
                SELECT item_id, material, expected_qty, actual_qty FROM inventory_discrepancy
                WHERE check_id = :id ORDER BY discrepancy_id OFFSET :offset LIMIT :limit
                """, "id", check, "offset", offset, "limit", limit).stream().map(r -> new WarehouseViews.Discrepancy(
                r.get("item_id", Long.class), r.get("material", String.class), r.get("expected_qty", Integer.class),
                r.get("actual_qty", Integer.class))).toList();
    }

    private static WarehouseViews.Site site(Tuple r) {
        return r == null ? null : new WarehouseViews.Site(r.get("warehouse_id", Long.class), r.get("name", String.class),
                r.get("point_id", Long.class), Points.point(r), r.get("capacity", Integer.class), r.get("occupied", Number.class).longValue(),
                r.get("quarantine_slots", Long.class), r.get("is_active", Boolean.class), r.get("revision", Long.class));
    }

    private static WarehouseViews.Stock stock(Tuple r) {
        return r == null ? null : new WarehouseViews.Stock(r.get("item_id", Long.class), r.get("mc_material", String.class),
                r.get("quantity", Integer.class), r.get("reserved_quantity", Integer.class),
                r.get("stack_size", Number.class).intValue(), r.get("quarantined", Boolean.class));
    }

    private static WarehouseViews.Work work(Tuple r) {
        return r == null ? null : new WarehouseViews.Work(r.get("message_id", UUID.class), r.get("order_id", Long.class),
                WorkKind.valueOf(r.get("kind", String.class)), r.get("state", String.class), report(r));
    }

    private static WarehouseViews.Inventory inventory(Tuple r) {
        if (r == null) return null;
        var rev = r.get("stock_revision", Long.class);
        return new WarehouseViews.Inventory(r.get("check_id", Long.class), r.get("warehouse_id", Long.class),
                r.get("message_id", UUID.class), r.get("status", String.class), rev == null ? 0 : rev,
                r.get("stale", Boolean.class), instant(r, "started_at"), instant(r, "finished_at"), report(r));
    }

    private static String report(Tuple r) {
        var value = r.get("report");
        return value == null ? null : value.toString();
    }
}
