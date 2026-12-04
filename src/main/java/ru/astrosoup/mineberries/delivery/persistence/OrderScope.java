package ru.astrosoup.mineberries.delivery.persistence;

import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.support.persistence.SqlStore;
import ru.astrosoup.mineberries.support.web.ApiProblem;

/** Provides participant identity and the shared order lock for disputes and settlement. */
@Repository
public class OrderScope extends SqlStore {
    public Parties get(long order, boolean lock) {
        var r = row("SELECT customer_id, seller_id, status FROM delivery_order WHERE order_id = :id"
                + (lock ? " FOR NO KEY UPDATE" : ""), "id", order);
        if (r == null) throw ApiProblem.missing();
        return new Parties(order, r.get("customer_id", Long.class), r.get("seller_id", Long.class), r.get("status", String.class));
    }

    public boolean verifiedLoss(long order) {
        return scalar("SELECT EXISTS (SELECT 1 FROM delivery_workflow WHERE order_id = :id AND plan = 'LOSS')",
                Boolean.class, "id", order);
    }

    /** Existing order identity and participants, independent of the delivery workflow version. */
    public record Parties(long orderId, long customerId, Long sellerId, String status) {
        public boolean involves(long user) { return user == customerId || sellerId != null && user == sellerId; }
    }
}
