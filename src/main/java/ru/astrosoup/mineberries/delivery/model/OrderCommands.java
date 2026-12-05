package ru.astrosoup.mineberries.delivery.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import ru.astrosoup.mineberries.bots.model.BotViews.Dispatch;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Status;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Line;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Work;

/** Creation requests and durable workflow state, independent of the order read entities. */
public final class OrderCommands {
    private OrderCommands() {}

    /** One route-specific order request; omit the platform-owned warehouse endpoint. */
    public record Create(Route type, Long buyerId, WorldPoint pickup, WorldPoint dropoff, List<Line> items,
                         BigDecimal sellerPrice) {}

    /** Confirmation returns the identity and current state, including on an idempotent retry. */
    public record Created(long orderId, Status status, BigDecimal goodsPrice, BigDecimal deliveryFee, BigDecimal totalPrice) {}

    /** The only supported settlement plans, stored before consulting the financial ledger. */
    public enum Plan { COMPLETE, CANCEL, BLOCKED_RETURN, EMPTY_PICKUP, LOSS }

    /** Commercial and operational fields of an order created by this workflow. */
    public record Managed(long id, Route route, Status status, long buyer, Long seller, long pickupId, long dropoffId,
                          BigDecimal total, BigDecimal goods, BigDecimal fee, Instant paidAt,
                          Instant cancelRequestedAt, Long deliveredPoint, Plan plan, boolean purchaseAtPickup) {
        public boolean involves(long user) { return user == buyer || seller != null && seller == user; }
        public boolean paidRoute() { return route != Route.PLAYER_TO_WAREHOUSE; }
        public boolean usesWarehouse() { return route != Route.PLAYER_TO_PLAYER; }
        public Created view() { return new Created(id, status, goods, fee, total); }
    }

    /** Order manifest line whose unit price was captured when a W2P order was created. */
    public record PricedLine(long itemId, int quantity, BigDecimal unitPrice) {}

    /** Read-only operator evidence; only actors with inventory.view receive the warehouse projection. */
    public record Logistics(Dispatch courier, List<Work> warehouse) {}
}
