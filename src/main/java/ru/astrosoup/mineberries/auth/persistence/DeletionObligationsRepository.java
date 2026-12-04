package ru.astrosoup.mineberries.auth.persistence;

import java.util.List;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;

/** Reads obligations from the business tables without changing their state. */
@Repository
public class DeletionObligationsRepository {
    @PersistenceContext
    private EntityManager entities;

    @SuppressWarnings("unchecked") // JPA's native query result is untyped even with a scalar result class.
    public List<String> unresolvedFor(long userId) {
        return entities.createNativeQuery("""
                WITH participant_orders AS (
                    SELECT order_id, closed_at FROM delivery_order WHERE customer_id = :userId OR seller_id = :userId
                )
                SELECT 'active_orders' AS reason WHERE EXISTS (
                    SELECT 1 FROM participant_orders WHERE closed_at IS NULL
                )
                UNION ALL
                SELECT 'active_deliveries' WHERE EXISTS (
                    SELECT 1 FROM courier_task c JOIN participant_orders o USING(order_id)
                    WHERE c.status IN ('ASSIGNED', 'ACCEPTED', 'PICKED_UP')
                ) OR EXISTS (
                    SELECT 1 FROM courier_dispatch c JOIN participant_orders o USING(order_id)
                    WHERE c.terminal_at IS NULL
                )
                UNION ALL
                SELECT 'cargo_recovery' WHERE EXISTS (
                    SELECT 1 FROM cargo_incident c JOIN participant_orders o USING(order_id)
                    WHERE c.status IN ('OPEN', 'RECOVERING')
                ) OR EXISTS (
                    SELECT 1 FROM warehouse_work w JOIN participant_orders o USING(order_id)
                    JOIN warehouse_parcel p USING(order_id) WHERE w.kind = 'INTAKE' AND p.cleared_at IS NULL
                    AND jsonb_array_length(w.report -> 'remainingItems') > 0
                )
                UNION ALL
                SELECT 'frozen_payments' WHERE EXISTS (
                    SELECT 1 FROM payment p WHERE p.status = 'FROZEN'
                    AND (p.payer_id = :userId OR p.order_id IN (SELECT order_id FROM participant_orders))
                )
                UNION ALL
                SELECT 'unreconciled_collection' WHERE EXISTS (
                    SELECT 1 FROM financial_operation WHERE account_id = :userId AND kind = 'COLLECT'
                    AND state IN ('SUBMITTED', 'UNKNOWN', 'LATE')
                )
                UNION ALL
                SELECT 'open_disputes' WHERE EXISTS (
                    SELECT 1 FROM dispute d WHERE d.status IN ('OPEN', 'IN_REVIEW')
                    AND (d.opener_id = :userId OR d.order_id IN (SELECT order_id FROM participant_orders))
                )
                UNION ALL
                SELECT 'unpaid_payouts' WHERE EXISTS (
                    SELECT 1 FROM seller_payout WHERE seller_id = :userId AND status IN ('PENDING', 'FAILED')
                ) OR EXISTS (
                    SELECT 1 FROM financial_operation WHERE account_id = :userId AND kind <> 'COLLECT'
                    AND state IN ('SUBMITTED', 'UNKNOWN', 'DECLINED')
                )
                UNION ALL
                SELECT 'pending_compensation' WHERE EXISTS (
                    SELECT 1 FROM compensation WHERE recipient_id = :userId AND status = 'PENDING'
                )
                UNION ALL
                SELECT 'unsold_stock' WHERE EXISTS (
                    SELECT 1 FROM seller_lot WHERE seller_id = :userId AND sold_quantity < quantity
                )
                ORDER BY reason
                """, String.class).setParameter("userId", userId).getResultList();
    }
}
