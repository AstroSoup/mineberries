package ru.astrosoup.mineberries.delivery.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;
import ru.astrosoup.mineberries.delivery.model.OrderViews;

/** Read mapping for a world point referenced by an order. */
@Entity(name = "DeliveryOrderPoint")
@Table(name = "point")
@Immutable
class OrderPointEntity {
    @Id @Column(name = "point_id")
    long id;
    String world;
    int x;
    int y;
    int z;

    protected OrderPointEntity() {}

    OrderViews.Point snapshot() {
        return new OrderViews.Point(world, x, y, z);
    }
}
