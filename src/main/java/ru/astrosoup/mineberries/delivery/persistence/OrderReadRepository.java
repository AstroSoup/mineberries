package ru.astrosoup.mineberries.delivery.persistence;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.delivery.model.OrderViews;

/** JPA queries for existing orders and trigger-generated history, with database-side participant scoping. */
@Repository
public class OrderReadRepository {
    private static final String PARTICIPATION = " AND (o.customerId = :participant OR o.sellerId = :participant)";

    @PersistenceContext
    private EntityManager entities;

    public List<OrderViews.Summary> list(Long participant, OrderViews.Status status, Long beforeId, int limit,
                                        LocalDateTime from, LocalDateTime to) {
        var jpql = "SELECT o FROM DeliveryOrderRead o WHERE 1 = 1"
                + participation(participant)
                + (status == null ? "" : " AND o.status = :status")
                + (beforeId == null ? "" : " AND o.id < :beforeId")
                + (from == null ? "" : " AND o.createdAt >= :from AND o.createdAt < :to")
                + " ORDER BY o.id DESC";
        var query = withParticipant(entities.createQuery(jpql, OrderReadEntity.class), participant);
        if (status != null) query.setParameter("status", status);
        if (beforeId != null) query.setParameter("beforeId", beforeId);
        if (from != null) query.setParameter("from", from).setParameter("to", to);
        return query.setMaxResults(limit).getResultList().stream().map(OrderReadEntity::summary).toList();
    }

    public Optional<OrderViews.Detail> detail(long orderId, Long participant) {
        var query = entities.createQuery("""
                SELECT o FROM DeliveryOrderRead o
                JOIN FETCH o.pickupPoint JOIN FETCH o.dropoffPoint WHERE o.id = :orderId
                """ + participation(participant), OrderReadEntity.class);
        var order = withParticipant(query, participant).setParameter("orderId", orderId).getSingleResultOrNull();
        if (order == null) return Optional.empty();

        var items = entities.createQuery("""
                SELECT l FROM DeliveryOrderLine l WHERE l.orderId = :orderId ORDER BY l.itemId
                """, OrderLineEntity.class).setParameter("orderId", orderId).getResultList().stream()
                .map(OrderLineEntity::snapshot).toList();
        var prices = (Object[]) entities.createNativeQuery("SELECT goods_price, fee FROM delivery_workflow WHERE order_id = :id")
                .setParameter("id", orderId).getSingleResultOrNull();
        return Optional.of(new OrderViews.Detail(order.summary(), order.pickupPoint.snapshot(),
                order.dropoffPoint.snapshot(), order.paidAt, order.confirmedAt, items,
                prices == null ? order.totalPrice : (BigDecimal) prices[0], prices == null ? BigDecimal.ZERO : (BigDecimal) prices[1]));
    }

    public Optional<List<OrderViews.StatusChange>> history(long orderId, Long participant, Long afterId, int limit) {
        var order = entities.createQuery("SELECT o.id FROM DeliveryOrderRead o WHERE o.id = :orderId"
                + participation(participant), Long.class);
        if (withParticipant(order, participant).setParameter("orderId", orderId).getSingleResultOrNull() == null) {
            return Optional.empty();
        }

        var query = entities.createQuery("SELECT h FROM DeliveryOrderStatusChange h WHERE h.orderId = :orderId"
                        + (afterId == null ? "" : " AND h.id > :afterId") + " ORDER BY h.id",
                OrderStatusChangeEntity.class).setParameter("orderId", orderId);
        if (afterId != null) query.setParameter("afterId", afterId);
        return Optional.of(query.setMaxResults(limit).getResultList().stream().map(OrderStatusChangeEntity::snapshot).toList());
    }

    private static String participation(Long participant) {
        return participant == null ? "" : PARTICIPATION;
    }

    private static <T> TypedQuery<T> withParticipant(TypedQuery<T> query, Long participant) {
        return participant == null ? query : query.setParameter("participant", participant);
    }
}
