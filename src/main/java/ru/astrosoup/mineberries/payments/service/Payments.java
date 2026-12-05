package ru.astrosoup.mineberries.payments.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletionException;

import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.messaging.banker.tasks.CollectPayment;
import ru.astrosoup.mineberries.messaging.banker.tasks.SendPayment;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.TaskState;
import ru.astrosoup.mineberries.messaging.common.exceptions.TaskFailedException;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.payments.model.FinancialOperation;
import ru.astrosoup.mineberries.payments.model.FinancialOperation.Kind;
import ru.astrosoup.mineberries.payments.model.FinancialOperation.State;
import ru.astrosoup.mineberries.payments.persistence.PaymentStore;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.persistence.UserStore;
import ru.astrosoup.mineberries.users.service.Access;

/** Owns all banker money tasks and settles only the exact authorized business obligation. */
@Service
public class Payments {
    private final PaymentStore rows;
    private final UserStore users;
    private final Access access;
    private final Operations operations;
    private final TaskManager tasks;
    private final Clock clock;

    Payments(PaymentStore rows, UserStore users, Access access, Operations operations, TaskManager tasks, Clock clock) {
        this.rows = rows;
        this.users = users;
        this.access = access;
        this.operations = operations;
        this.tasks = tasks;
        this.clock = clock;
    }

    @PostConstruct
    void attach() {
        tasks.reattach(CollectPayment.class, this::collected);
        tasks.reattach(SendPayment.class, this::sent);
    }

    /** Starts collection for an already created paid-route order. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void collect(long orderId) {
        var order = order(orderId);
        if (order.type() == Route.PLAYER_TO_WAREHOUSE) throw ApiProblem.conflict("collection_not_required");
        var payer = access.profile(order.customerId(), true);
        if (rows.operation(orderId, Kind.COLLECT) != null) return;
        if (!payer.active()) throw ApiProblem.conflict("account_unavailable");
        if (rows.alreadyCollecting(payer.userId(), payer.nickname())) throw ApiProblem.conflict("collection_already_active");
        var task = new CollectPayment(payer.nickname(), ApiProblem.money(order.price()));
        rows.add(orderId, payer.userId(), Kind.COLLECT, order.price(), payer.nickname(), task.id(), null, clock.instant());
        tasks.submit(task);
    }

    /** Releases W2P funds locally; P2P sends the snapshotted seller amount and retains the fee. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(long orderId, BigDecimal sellerAmount) {
        var order = order(orderId);
        if (order.type() == Route.PLAYER_TO_WAREHOUSE) throw ApiProblem.conflict("settlement_not_required");
        var frozen = rows.frozen(orderId, true);
        if (alreadySettling(orderId, Kind.RELEASE)) return;
        requireFrozen(frozen);
        if (order.type() == Route.WAREHOUSE_TO_PLAYER) {
            var now = clock.instant();
            long id = rows.add(orderId, order.customerId(), Kind.RELEASE, frozen.amount(), null, null, null, now);
            rows.settle(orderId, Kind.RELEASE, id, now);
            rows.finish(id, State.CONFIRMED, now, null);
        } else {
            transfer(orderId, order.sellerId(), Kind.RELEASE, within(sellerAmount, frozen.amount()), null);
        }
    }

    /** Submits the one authorized refund, which may exclude the snapshotted P2P fee. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void refund(long orderId, BigDecimal amount) {
        var order = order(orderId);
        var frozen = rows.frozen(orderId, true);
        if (alreadySettling(orderId, Kind.REFUND)) return;
        requireFrozen(frozen);
        transfer(orderId, order.customerId(), Kind.REFUND, within(amount, frozen.amount()), null);
    }

    /** Pays a P2W seller once: after verified pickup on new orders, or verified intake on legacy orders. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void intake(long orderId, BigDecimal verifiedAmount) {
        var order = order(orderId);
        if (order.type() != Route.PLAYER_TO_WAREHOUSE) throw ApiProblem.conflict("not_warehouse_intake");
        if (verifiedAmount.signum() == 0) return;
        // Lock the seller for the nickname snapshot and duplicate checks.
        access.profile(order.sellerId(), true);
        if (rows.operation(orderId, Kind.INTAKE) == null) {
            transfer(orderId, order.sellerId(), Kind.INTAKE, ApiProblem.money(verifiedAmount), null);
        }
    }

    /** Acquires the same account lock as settlement before Warehouse locks its stock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockIntakePayee(long orderId) {
        var order = order(orderId);
        if (order.type() != Route.PLAYER_TO_WAREHOUSE) throw ApiProblem.conflict("not_warehouse_intake");
        access.profile(order.sellerId(), true);
    }

    /** Called only by the moderation transaction that created an approved compensation row. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void compensate(long compensation) {
        if (rows.hasCompensation(compensation)) return;
        var award = rows.lockApprovedAward(compensation);
        if (award == null || !order(award.orderId()).involves(award.recipientId())) throw ApiProblem.conflict("award_not_authorized");
        if (!rows.hasCompensation(compensation)) {
            transfer(award.orderId(), award.recipientId(), Kind.COMPENSATION, award.amount(), compensation);
        }
    }

    @Transactional(readOnly = true)
    public FinancialOperation operation(long order, Kind kind) { return rows.operation(order, kind); }

    @Transactional(readOnly = true)
    public List<FinancialOperation.View> orderPayments(SessionIdentity caller, long id, boolean admin) {
        long user = access.require(caller, admin ? "payment.view_all" : "payment.view_own");
        if (!order(id).involves(user) && !admin) throw ApiProblem.missing();
        return rows.byOrder(id).stream().map(FinancialOperation::view).toList();
    }

    @Transactional(readOnly = true)
    public List<FinancialOperation.View> payouts(SessionIdentity caller, long before, int limit) {
        if (before < 1) throw ApiProblem.invalid();
        return rows.payouts(access.require(caller, "payout.view_own"), before, ApiProblem.limit(limit))
                .stream().map(FinancialOperation::view).toList();
    }

    private void transfer(long order, long recipient, Kind kind, BigDecimal amount, Long compensation) {
        var account = access.profile(recipient, true);
        if (account.status().equals("DELETED")) throw ApiProblem.conflict("account_deleted");
        var task = new SendPayment(account.nickname(), amount);
        rows.add(order, recipient, kind, amount, account.nickname(), task.id(), compensation, clock.instant());
        tasks.submit(task);
    }

    private void collected(CollectPayment task) {
        var op = pending(task);
        if (op == null) return;
        if (task.state() != TaskState.COMPLETED) {
            finish(op, failure(task), null);
            return;
        }
        var result = task.result().join();
        var state = !matches(op, result.payerNickname(), result.amount(), result.paidAt()) ? State.UNKNOWN
                : rows.late(task.id()) ? State.LATE : State.CONFIRMED;
        if (state == State.CONFIRMED) rows.freeze(op, result.paidAt());
        finish(op, state, result.paidAt());
    }

    private void sent(SendPayment task) {
        var op = pending(task);
        if (op == null) return;
        if (task.state() != TaskState.COMPLETED) {
            finish(op, failure(task), null);
            return;
        }
        var result = task.result().join();
        var state = matches(op, result.recipientNickname(), result.amount(), result.paidAt()) ? State.CONFIRMED : State.UNKNOWN;
        if (state == State.CONFIRMED) {
            if (op.kind() == Kind.RELEASE || op.kind() == Kind.REFUND) rows.settle(op.orderId(), op.kind(), op.id(), result.paidAt());
            if (op.kind() == Kind.COMPENSATION) rows.settleCompensation(op.compensationId(), op.id());
        }
        finish(op, state, result.paidAt());
    }

    private FinancialOperation pending(AbstractTask<?> task) {
        if (!task.state().isTerminal()) return null;
        var op = rows.lockTask(task.id());
        return op == null || op.state() != State.SUBMITTED ? null : op;
    }

    private static boolean matches(FinancialOperation op, String nickname, BigDecimal amount, Instant at) {
        return op.nickname().equalsIgnoreCase(nickname) && op.amount().compareTo(amount) == 0
                && !at.isBefore(op.createdAt().minusSeconds(5));
    }

    private static State failure(AbstractTask<?> task) {
        if (task.state() == TaskState.CANCELLED) return State.DECLINED;
        try {
            task.result().join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof TaskFailedException failed && !failed.error().outcomeUnknown()) {
                return State.DECLINED;
            }
        }
        return State.UNKNOWN;
    }

    private void finish(FinancialOperation op, State state, Instant observed) {
        rows.finish(op.id(), state, clock.instant(), observed);
        if (state == State.UNKNOWN || state == State.LATE || state == State.DECLINED && op.kind() != Kind.COLLECT) {
            operations.report(op.orderId(), "PAYMENT_ERROR", "HIGH", "Financial operation " + op.id() + ": " + state);
        }
        if (state == State.CONFIRMED) {
            users.notify(op.accountId(), "PAYMENT", "Payment operation " + op.id() + " confirmed");
            operations.audit(op.accountId(), op.orderId(), "PAYMENT_CONFIRMED", "Financial operation " + op.id());
        }
    }

    private boolean alreadySettling(long orderId, Kind kind) {
        var existing = rows.settlement(orderId);
        if (existing == null) return false;
        if (existing.kind() != kind) throw ApiProblem.conflict("settlement_already_chosen");
        return true;
    }

    private PaymentStore.Order order(long id) {
        var order = rows.order(id);
        if (order == null) throw ApiProblem.missing();
        return order;
    }

    private static void requireFrozen(PaymentStore.Frozen payment) {
        if (payment == null || !payment.status().equals("FROZEN")) throw ApiProblem.conflict("payment_not_frozen");
    }

    private static BigDecimal within(BigDecimal amount, BigDecimal frozen) {
        if (ApiProblem.money(amount).compareTo(frozen) > 0) throw ApiProblem.invalid();
        return amount;
    }
}
