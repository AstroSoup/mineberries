package ru.astrosoup.mineberries.payments.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.payments.model.FinancialOperation;
import ru.astrosoup.mineberries.payments.model.FinancialOperation.Kind;
import ru.astrosoup.mineberries.payments.model.FinancialOperation.State;
import ru.astrosoup.mineberries.support.persistence.SqlStore;

/** JPA storage of payment operations and accounting entries in PostgreSQL. */
@Repository
public class PaymentStore extends SqlStore {
    public Order order(long id) {
        var row = row("SELECT type, customer_id, seller_id, total_price FROM delivery_order WHERE order_id = :id", "id", id);
        return row == null ? null : new Order(Route.valueOf(row.get("type", String.class)), row.get("customer_id", Long.class),
                row.get("seller_id", Long.class), row.get("total_price", BigDecimal.class));
    }

    public FinancialOperation operation(long order, Kind kind) {
        return operation(row("SELECT * FROM financial_operation WHERE order_id = :id AND kind = :kind ORDER BY operation_id LIMIT 1",
                "id", order, "kind", kind.name()));
    }

    public FinancialOperation settlement(long order) {
        return operation(row("SELECT * FROM financial_operation WHERE order_id = :id AND kind IN ('RELEASE', 'REFUND')",
                "id", order));
    }

    public FinancialOperation lockTask(UUID task) {
        return operation(row("SELECT * FROM financial_operation WHERE task_id = :task FOR UPDATE", "task", task));
    }

    public boolean alreadyCollecting(long account, String nickname) {
        return scalar("""
                SELECT EXISTS (SELECT 1 FROM financial_operation WHERE
                    (account_id = :account OR lower(expected_nickname) = lower(:name)) AND kind = 'COLLECT'
                    AND state IN ('SUBMITTED', 'UNKNOWN'))
                """, Boolean.class, "account", account, "name", nickname);
    }

    public boolean late(UUID task) {
        return Boolean.TRUE.equals(scalar("SELECT completed_late FROM task WHERE task_id = :id", Boolean.class, "id", task));
    }

    public boolean hasCompensation(long caseId) {
        return scalar("SELECT EXISTS (SELECT 1 FROM financial_operation WHERE compensation_id = :id)",
                Boolean.class, "id", caseId);
    }

    public Award lockApprovedAward(long id) {
        var r = row("""
                SELECT d.order_id, c.recipient_id, c.amount FROM compensation c JOIN dispute d USING (dispute_id)
                WHERE c.compensation_id = :id AND c.status = 'PENDING' AND d.status = 'RESOLVED'
                FOR NO KEY UPDATE OF c
                """, "id", id);
        return r == null ? null : new Award(r.get("order_id", Long.class), r.get("recipient_id", Long.class),
                r.get("amount", BigDecimal.class));
    }

    public long add(long order, long account, Kind kind, BigDecimal amount, String nickname,
                    UUID taskId, Long compensation, Instant now) {
        return scalar("""
                INSERT INTO financial_operation (order_id, account_id, kind, state, amount,
                    expected_nickname, task_id, compensation_id, created_at)
                VALUES (:orderId, :account, :kind, 'SUBMITTED', :amount, :nick, :task, :compensation, :now)
                RETURNING operation_id
                """, Long.class, "orderId", order, "account", account, "kind", kind.name(), "amount", amount,
                "nick", nickname, "task", taskId, "compensation", compensation, "now", now);
    }

    public void finish(long id, State state, Instant at, Instant receivedAt) {
        write("""
                UPDATE financial_operation SET state = :state, finished_at = :now, occurred_at = :observed
                WHERE operation_id = :id AND state = 'SUBMITTED'
                """, "id", id, "state", state.name(), "now", at, "observed", receivedAt);
    }

    public List<FinancialOperation> byOrder(long order) {
        return rows("SELECT * FROM financial_operation WHERE order_id = :orderId ORDER BY operation_id",
                "orderId", order).stream().map(PaymentStore::operation).toList();
    }

    public List<FinancialOperation> payouts(long recipient, long before, int limit) {
        return rows("""
                SELECT * FROM financial_operation WHERE account_id = :user AND task_id IS NOT NULL AND kind <> 'COLLECT'
                AND operation_id < :before ORDER BY operation_id DESC LIMIT :limit
                """, "user", recipient, "before", before, "limit", limit).stream().map(PaymentStore::operation).toList();
    }

    public Frozen frozen(long order, boolean lock) {
        var row = row("SELECT payment_id, status, amount FROM payment WHERE order_id = :id" + (lock ? " FOR UPDATE" : ""),
                "id", order);
        return row == null ? null : new Frozen(row.get("payment_id", Long.class), row.get("status", String.class),
                row.get("amount", BigDecimal.class));
    }

    public void freeze(FinancialOperation op, Instant paidAt) {
        long id = scalar("""
                INSERT INTO payment (order_id, payer_id, amount, frozen_at)
                VALUES (:orderId, :payer, :amount, :paidAt) RETURNING payment_id
                """, Long.class, "orderId", op.orderId(), "payer", op.accountId(), "amount", op.amount(),
                "paidAt", LocalDateTime.ofInstant(paidAt, ZoneOffset.UTC));
        ledger(id, "FREEZE", op.id());
    }

    public void settle(long order, Kind kind, long operation, Instant at) {
        var payment = frozen(order, true);
        if (payment == null || !payment.status().equals("FROZEN")) throw new IllegalStateException("Payment is not frozen");
        write("""
                UPDATE payment SET status = :status, released_at = :at WHERE payment_id = :id
                """, "id", payment.id(), "status", kind == Kind.REFUND ? "REFUNDED" : "RELEASED",
                "at", LocalDateTime.ofInstant(at, ZoneOffset.UTC));
        ledger(payment.id(), kind.name(), operation);
    }

    public void settleCompensation(long id, long operation) {
        write("UPDATE compensation SET status = 'PAID' WHERE compensation_id = :id AND status = 'PENDING'", "id", id);
        write("""
                INSERT INTO compensation_transaction (compensation_id, type, idempotency_key) VALUES (:id, 'PAYOUT', :key)
                """, "id", id, "key", "financial:" + operation);
    }

    private void ledger(long id, String type, long operation) {
        write("""
                INSERT INTO payment_transaction (payment_id, type, idempotency_key) VALUES (:payment, :type, :key)
                """, "payment", id, "type", type, "key", "financial:" + operation);
    }

    private static FinancialOperation operation(Tuple row) {
        return row == null ? null : new FinancialOperation(row.get("operation_id", Long.class), row.get("order_id", Long.class),
                row.get("account_id", Long.class), Kind.valueOf(row.get("kind", String.class)),
                State.valueOf(row.get("state", String.class)), row.get("amount", BigDecimal.class),
                row.get("expected_nickname", String.class), row.get("task_id", UUID.class),
                row.get("compensation_id", Long.class), instant(row, "created_at"), instant(row, "finished_at"),
                instant(row, "occurred_at"));
    }

    /** Immutable commercial fields used for correlating banker work. */
    public record Order(Route type, long customerId, Long sellerId, BigDecimal price) {
        public boolean involves(long user) { return customerId == user || sellerId != null && sellerId == user; }
    }

    /** Amount and state of the payment settled through the financial ledger. */
    public record Frozen(long id, String status, BigDecimal amount) {}

    /** Financial terms from a committed or transactionally approved moderation decision. */
    public record Award(long orderId, long recipientId, BigDecimal amount) {}
}
