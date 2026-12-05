package ru.astrosoup.mineberries.moderation.service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.Avatar;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;
import ru.astrosoup.mineberries.auth.service.AuthProblem;
import ru.astrosoup.mineberries.delivery.persistence.OrderScope;
import ru.astrosoup.mineberries.moderation.model.ModerationViews.*;
import ru.astrosoup.mineberries.moderation.persistence.DisputeStore;
import ru.astrosoup.mineberries.payments.model.FinancialOperation;
import ru.astrosoup.mineberries.payments.service.Payments;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.persistence.UserStore;
import ru.astrosoup.mineberries.users.service.Access;

/** Authorizes dispute holds, private evidence and adjudication, without running money tasks itself. */
@Service
@Transactional
public class Disputes {
    private static final Set<String> CLAIMABLE = Set.of("IN_TRANSIT", "WAITING_RECIPIENT", "RECOVERING", "DELIVERED",
            "CARGO_LOST", "COMPLETED", "DISPUTED", "CANCELLING", "REVIEW", "INTAKE", "RESTOCKING", "SETTLING");

    private final OrderScope orders;
    private final DisputeStore rows;
    private final Access access;
    private final UserStore users;
    private final Operations operations;
    private final Payments payments;

    Disputes(OrderScope orders, DisputeStore rows, Access access, UserStore users, Operations operations, Payments payments) {
        this.orders = orders;
        this.rows = rows;
        this.access = access;
        this.users = users;
        this.operations = operations;
        this.payments = payments;
    }

    public Dispute open(SessionIdentity caller, long id, Claim type, String description) {
        long opener = access.require(caller, "dispute.open");
        var order = orders.get(id, true);
        if (!order.involves(opener)) throw ApiProblem.missing();
        if (!access.profile(opener, true).active()) throw ApiProblem.forbidden();
        if (!CLAIMABLE.contains(order.status()) && !(order.status().equals("CANCELLED") && orders.verifiedLoss(id))) {
            throw ApiProblem.conflict("dispute_not_available");
        }
        if (type == null) throw ApiProblem.invalid();
        if (rows.hasClaim(id, opener)) throw ApiProblem.conflict("dispute_already_open");
        long dispute = rows.open(id, opener, type, ApiProblem.text(description, 4000));
        operations.disputeOpened(dispute);
        notifyParties(order, "Dispute " + dispute + " opened");
        operations.audit(opener, id, "DISPUTE_OPENED", "Opened dispute " + dispute);
        return rows.get(dispute, false);
    }

    @Transactional(readOnly = true)
    public List<Dispute> list(SessionIdentity caller, Long orderId, Status state, long before, int limit, boolean admin) {
        if (before < 1) throw ApiProblem.invalid();
        long actor = access.require(caller, admin ? "dispute.view_all" : "dispute.view_own");
        if (!admin && (orderId == null || !orders.get(orderId, false).involves(actor))) throw ApiProblem.missing();
        return rows.list(orderId, state, before, ApiProblem.limit(limit));
    }

    @Transactional(readOnly = true)
    public Dispute read(SessionIdentity caller, long id) {
        authorizeRead(caller, id);
        return rows.get(id, false);
    }

    public void take(SessionIdentity caller, long id) {
        long actor = access.require(caller, "dispute.take");
        var order = orders.get(rows.orderId(id), true);
        if (order.involves(actor)) throw ApiProblem.forbidden();
        var current = rows.get(id, true);
        if (Objects.equals(current.adminId(), actor) && current.open()) return;
        if (current.status() != Status.OPEN) throw ApiProblem.conflict("dispute_not_open");
        rows.take(id, actor);
        operations.audit(actor, order.orderId(), "DISPUTE_ASSIGNED", "Dispute " + id + " taken for review");
    }

    public void decide(SessionIdentity caller, long id, boolean approved, String reason, Long recipient, BigDecimal amount) {
        long actor = access.require(caller, approved ? "dispute.resolve" : "dispute.reject");
        var order = orders.get(rows.orderId(id), true);
        if (order.involves(actor)) throw ApiProblem.forbidden();
        var dispute = rows.get(id, true);
        ApiProblem.text(reason, 4000);
        if (dispute.status() != Status.IN_REVIEW || !Objects.equals(dispute.adminId(), actor)) {
            throw ApiProblem.conflict("dispute_not_assigned");
        }
        Long award = null;
        if (recipient != null || amount != null) {
            access.require(caller, "compensation.assign");
            if (!approved || recipient == null || !order.involves(recipient)) throw ApiProblem.invalid();
            if (access.profile(recipient, true).status().equals("DELETED")) throw ApiProblem.conflict("account_deleted");
            var value = ApiProblem.money(amount);
            award = rows.award(id, actor, recipient, value);
        }
        rows.close(id, approved ? Status.RESOLVED : Status.REJECTED, reason);
        if (award != null) {
            payments.compensate(award);
            operations.audit(actor, order.orderId(), "COMPENSATION_AUTHORIZED", "Approved award " + award + " for dispute " + id);
        }
        notifyParties(order, "Dispute " + id + " " + (approved ? "resolved" : "rejected"));
        operations.audit(actor, order.orderId(), "DISPUTE_DECIDED", "Decided dispute " + id);
    }

    /** The direct loss workflow still records a case and uses the same single-payment obligation path. */
    public void compensateLoss(SessionIdentity caller, long id, long recipient, BigDecimal amount, String reason) {
        long actor = access.require(caller, "compensation.assign");
        access.require(caller, "dispute.resolve");
        var order = orders.get(id, true);
        if (order.involves(actor)) throw ApiProblem.forbidden();
        if (!orders.verifiedLoss(id)) throw ApiProblem.conflict("cargo_loss_not_verified");
        if (!order.involves(recipient)) throw ApiProblem.invalid();
        if (access.profile(recipient, true).status().equals("DELETED")) throw ApiProblem.conflict("account_deleted");
        var value = ApiProblem.money(amount);
        var dispute = rows.adminLoss(id, actor, ApiProblem.text(reason, 4000));
        if (dispute == null) throw ApiProblem.conflict("loss_award_already_authorized");
        var award = rows.award(dispute, actor, recipient, value);
        payments.compensate(award);
        notifyParties(order, "Compensation " + award + " authorized for order " + id);
        operations.audit(actor, id, "COMPENSATION_AUTHORIZED", "Approved verified-loss award " + award);
    }

    @Transactional(readOnly = true)
    public List<Evidence> evidence(SessionIdentity caller, long id) {
        authorizeRead(caller, id);
        return rows.evidence(id);
    }

    @Transactional(readOnly = true)
    public Avatar image(SessionIdentity caller, long id, long file) {
        authorizeRead(caller, id);
        var image = rows.image(id, file);
        if (image == null) throw ApiProblem.missing();
        return image;
    }

    public long attach(SessionIdentity caller, long id, String type, byte[] input) {
        long owner = access.require(caller, "dispute.attach");
        var order = orders.get(rows.orderId(id), true);
        var dispute = rows.get(id, true);
        if (!order.involves(owner) || !Objects.equals(dispute.openerId(), owner)) throw ApiProblem.missing();
        if (!dispute.open() || rows.evidence(id).size() >= 5) throw ApiProblem.conflict("evidence_limit_or_closed");
        try {
            return rows.attach(id, AccountAvatar.normalize(type, input));
        } catch (AuthProblem invalid) {
            throw new ApiProblem(invalid.status(), invalid.code());
        }
    }

    /** The caller must take the same order lock as dispute open/close before acting on this answer. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean held(long order) { return rows.held(order); }

    /** Records exactly the refund already authorized by the verified-loss workflow. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void automaticLoss(long order, FinancialOperation refund) {
        if (refund == null || refund.orderId() != order || refund.kind() != FinancialOperation.Kind.REFUND) {
            throw new IllegalStateException("System loss case requires an order refund");
        }
        var id = rows.systemLoss(order, refund.id());
        if (id != null) {
            operations.audit(null, order, "AUTOMATIC_LOSS_REFUND", "Loss case " + id + " linked to refund " + refund.id());
            operations.disputeOpened(id);
        }
    }

    private void authorizeRead(SessionIdentity caller, long dispute) {
        if (caller != null && access.permitted(caller.userId(), "dispute.view_all")) {
            rows.orderId(dispute);
            return;
        }
        long actor = access.require(caller, "dispute.view_own");
        if (!orders.get(rows.orderId(dispute), false).involves(actor)) throw ApiProblem.missing();
    }

    private void notifyParties(OrderScope.Parties order, String text) {
        users.notify(order.customerId(), "DISPUTE", text);
        if (order.sellerId() != null && order.sellerId() != order.customerId()) users.notify(order.sellerId(), "DISPUTE", text);
    }
}
