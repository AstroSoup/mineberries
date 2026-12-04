package ru.astrosoup.mineberries.delivery.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** Order snapshots shared by the delivery read service and REST layer. */
public final class OrderViews {
    private OrderViews() {}

    /** The route stored on an order, independently of its current status. */
    public enum Route {
        WAREHOUSE_TO_PLAYER, PLAYER_TO_WAREHOUSE, PLAYER_TO_PLAYER
    }

    /** Order statuses supported by the committed database schema. */
    public enum Status {
        OFFERED, AWAITING_PAYMENT, QUEUED, DISPATCHED, ASSIGNED, IN_TRANSIT, WAITING_RECIPIENT,
        RECOVERING, CANCELLING, RESTOCKING, INTAKE, DELIVERED, CARGO_LOST, SETTLING, REVIEW,
        DISPUTED, COMPLETED, CANCELLED
    }

    /** Stored commercial total and lifecycle state, scoped to an authorized caller. */
    public record Summary(long orderId, Route type, Status status, long customerId, Long sellerId,
                          BigDecimal totalPrice, LocalDateTime createdAt, LocalDateTime closedAt) {}

    /** Order and line snapshots with the requested pickup and drop-off points. */
    public record Detail(Summary order, Point pickupPoint, Point dropoffPoint, LocalDateTime paidAt,
                         LocalDateTime confirmedAt, List<Line> items, BigDecimal goodsPrice, BigDecimal deliveryFee) {}

    /** Requested location stored on the order; not a courier's position or a custody observation. */
    public record Point(String world, int x, int y, int z) {}

    /** Ordered quantity and the recorded unit price, not the current catalog price. */
    public record Line(long itemId, int quantity, BigDecimal unitPrice) {}

    /** A transition recorded by the database's order-status trigger. */
    public record StatusChange(long historyId, Status oldStatus, Status newStatus, LocalDateTime changedAt) {}

    /** A bounded page; the next cursor is null when there were no more matching rows. */
    public record Page<T>(List<T> items, Long nextCursor) {}
}
