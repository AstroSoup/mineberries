package ru.astrosoup.mineberries.warehouse.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;

/** Warehouse snapshots and explicit order-linked accounting states. */
public final class WarehouseViews {
    private WarehouseViews() {}

    /** Catalog values and the largest available quantity at any single active warehouse. */
    public record Item(long itemId, long categoryId, String name, String material, BigDecimal sellPrice,
                       BigDecimal buyoutPrice, int stackSize, int available, boolean active, boolean hasImage) {
        public PublicItem publicView() {
            return new PublicItem(itemId, categoryId, name, material, sellPrice, stackSize, available, hasImage);
        }
    }

    /** Public card without internal image keys or supplier pricing. */
    public record PublicItem(long itemId, long categoryId, String name, String material, BigDecimal sellPrice,
                             int stackSize, int available, boolean hasImage) {}

    /** A catalog classification with an optional parent. */
    public record Category(long categoryId, Long parentId, String name) {}

    /** A warehouse and its physical and committed slot usage. */
    public record Site(long warehouseId, String name, long pointId, WorldPoint point, int capacity,
                       long occupiedSlots, long quarantineSlots, boolean active, long revision) {}

    /** Accounting balance for one warehouse and material. */
    public record Stock(long itemId, String material, int quantity, int reserved, int stackSize, boolean quarantined) {
        public int available() { return quarantined ? 0 : quantity - reserved; }
    }

    /** An order line requested for a stock-backed operation. */
    public record Line(long itemId, int quantity) {}

    /** Single-warehouse hold linked to an immutable order manifest. */
    public record Reservation(long orderId, long warehouseId, boolean inbound, int slots, String state) {}

    /** Distinguishes physical tasks that may have the same parcel payload but different effects. */
    public enum WorkKind { ALLOCATE, RELEASE, LOAD, INTAKE, RESTOCK }

    /** Persistent supervisor result for an order, read by the order orchestrator. */
    public record Work(UUID taskId, long orderId, WorkKind kind, String state, String report) {
        public boolean confirmed() { return "CONFIRMED".equals(state); }
        public boolean needsReview() { return "REVIEW".equals(state); }
    }

    /** Status and physical report of a warehouse inventory operation. */
    public record Inventory(long checkId, long warehouseId, UUID taskId, String status, long revision,
                            boolean stale, Instant startedAt, Instant finishedAt, String report) {}

    /** A difference recomputed by Service A against the expected snapshot for the check. */
    public record Discrepancy(Long itemId, String material, int expected, int actual) {}
}
