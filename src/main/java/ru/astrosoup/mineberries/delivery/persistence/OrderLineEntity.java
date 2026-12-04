package ru.astrosoup.mineberries.delivery.persistence;

import java.io.Serializable;
import java.math.BigDecimal;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;
import ru.astrosoup.mineberries.delivery.model.OrderViews;

/** Read mapping for a stored order line and its immutable price snapshot. */
@Entity(name = "DeliveryOrderLine")
@Table(name = "order_item")
@IdClass(OrderLineEntity.Key.class)
@Immutable
class OrderLineEntity {
    @Id long orderId;
    @Id long itemId;
    int quantity;
    BigDecimal unitPrice;

    protected OrderLineEntity() {}

    OrderViews.Line snapshot() {
        return new OrderViews.Line(itemId, quantity, unitPrice);
    }

    /** Composite identity of a catalog item within one order. */
    public record Key(long orderId, long itemId) implements Serializable {}
}
