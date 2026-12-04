package ru.astrosoup.mineberries.delivery.persistence;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;
import ru.astrosoup.mineberries.delivery.model.OrderViews;

/** Read mapping for a persisted order; this mapping does not advance its lifecycle. */
@Entity(name = "DeliveryOrderRead")
@Table(name = "delivery_order")
@Immutable
class OrderReadEntity {
    @Id @Column(name = "order_id")
    long id;
    @Enumerated(EnumType.STRING)
    OrderViews.Route type;
    @Enumerated(EnumType.STRING)
    OrderViews.Status status;
    long customerId;
    Long sellerId;
    BigDecimal totalPrice;
    LocalDateTime createdAt;
    LocalDateTime paidAt;
    LocalDateTime confirmedAt;
    LocalDateTime closedAt;
    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "pickup_point_id")
    OrderPointEntity pickupPoint;
    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "dropoff_point_id")
    OrderPointEntity dropoffPoint;

    protected OrderReadEntity() {}

    OrderViews.Summary summary() {
        return new OrderViews.Summary(id, type, status, customerId, sellerId, totalPrice, createdAt, closedAt);
    }
}
