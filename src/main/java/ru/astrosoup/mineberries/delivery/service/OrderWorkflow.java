package ru.astrosoup.mineberries.delivery.service;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.bots.model.BotViews.Dispatch;
import ru.astrosoup.mineberries.bots.model.BotViews.Tracking;
import ru.astrosoup.mineberries.bots.service.Dispatches;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Managed;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Plan;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Logistics;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Status;
import ru.astrosoup.mineberries.delivery.persistence.DeliveryStore;
import ru.astrosoup.mineberries.delivery.persistence.OrderScope;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult.Reason;
import ru.astrosoup.mineberries.messaging.courier.tasks.TransportParcel;
import ru.astrosoup.mineberries.moderation.service.Disputes;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.payments.model.FinancialOperation.Kind;
import ru.astrosoup.mineberries.payments.model.FinancialOperation.State;
import ru.astrosoup.mineberries.payments.service.Payments;
import ru.astrosoup.mineberries.support.persistence.Points;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.persistence.UserStore;
import ru.astrosoup.mineberries.users.service.Access;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.WorkKind;
import ru.astrosoup.mineberries.warehouse.service.Warehouses;

/** Reconciles durable payment, supervisor and courier projections under a common order lock. */
@Service
@Transactional
public class OrderWorkflow {
    private static final EnumSet<Status> CANCELLABLE = EnumSet.of(Status.AWAITING_PAYMENT, Status.QUEUED, Status.DISPATCHED,
            Status.ASSIGNED, Status.IN_TRANSIT, Status.WAITING_RECIPIENT, Status.RECOVERING);
    private final DeliveryStore rows;
    private final OrderScope scope;
    private final Points points;
    private final Payments payments;
    private final Warehouses warehouses;
    private final Dispatches dispatches;
    private final Disputes disputes;
    private final Operations operations;
    private final UserStore users;
    private final Access access;
    private final TaskManager tasks;
    private final Clock clock;
    private final Duration delay;

    OrderWorkflow(DeliveryStore rows, OrderScope scope, Points points, Payments payments, Warehouses warehouses,
                  Dispatches dispatches, Disputes disputes, Operations operations, UserStore users, Access access,
                  TaskManager tasks, Clock clock, @Value("${mineberries.delivery.reconcile-interval:500ms}") Duration delay) {
        if (delay.isZero() || delay.isNegative()) throw new IllegalArgumentException("Invalid reconciliation interval");
        this.rows = rows;
        this.scope = scope;
        this.points = points;
        this.payments = payments;
        this.warehouses = warehouses;
        this.dispatches = dispatches;
        this.disputes = disputes;
        this.operations = operations;
        this.users = users;
        this.access = access;
        this.tasks = tasks;
        this.clock = clock;
        this.delay = delay;
    }

    public void decideOffer(SessionIdentity caller, long id, boolean accept) {
        long actor = access.require(caller, accept ? "order.create" : "order.cancel_own");
        var order = owned(id, actor);
        if (order.route() != Route.PLAYER_TO_PLAYER || actor != order.buyer()) throw ApiProblem.forbidden();
        if (order.status() != Status.OFFERED) throw ApiProblem.conflict("offer_not_open");
        if (accept) {
            access.lockActiveAccounts(order.buyer(), order.seller());
            payments.collect(id);
            advanceTo(order, Status.AWAITING_PAYMENT, "Buyer accepted the quote");
            rows.checkAgain(id, clock.instant());
        } else {
            advanceTo(order, Status.CANCELLED, "Buyer refused the quote");
        }
        operations.audit(actor, id, accept ? "OFFER_ACCEPTED" : "OFFER_REFUSED", "Buyer decided on offer");
    }

    public void cancel(SessionIdentity caller, long id) {
        long actor = access.require(caller, "order.cancel_own");
        var order = owned(id, actor);
        if (order.status() == Status.CANCELLING || order.status() == Status.CANCELLED) return;
        if (order.purchaseAtPickup()) {
            var dispatch = dispatches.find(id);
            if (dispatch != null && dispatch.pickupProof() != null) throw ApiProblem.conflict("pickup_already_purchased");
        }
        if (order.status() == Status.OFFERED) {
            advanceTo(order, Status.CANCELLED, "Participant withdrew the offer");
        } else {
            if (!CANCELLABLE.contains(order.status())) throw ApiProblem.conflict("cancellation_not_available");
            rows.cancel(id, clock.instant());
            advanceTo(order, Status.CANCELLING, "Participant requested cancellation; awaiting safe outcome");
        }
        operations.audit(actor, id, "ORDER_CANCEL_REQUESTED", "Participant requested cancellation");
    }

    public void receipt(SessionIdentity caller, long id, boolean force, String reason) {
        long actor = access.require(caller, force ? "order.force_complete" : "order.confirm_receipt");
        var order = force ? managed(id, true) : owned(id, actor);
        if (force) {
            if (order.involves(actor)) throw ApiProblem.forbidden();
            ApiProblem.text(reason, 4000);
        } else if (actor != order.buyer()) throw ApiProblem.forbidden();
        if (!order.paidRoute() || order.status() != Status.DELIVERED) {
            throw ApiProblem.conflict("receipt_not_available");
        }
        if (disputes.held(id)) throw ApiProblem.conflict("dispute_holds_order");
        rows.receipt(id);
        plan(order, Plan.COMPLETE, Status.SETTLING, force ? reason : "Buyer confirmed receipt");
        payments.release(id, order.goods());
        operations.audit(actor, id, force ? "ORDER_FORCE_COMPLETED" : "ORDER_RECEIPT_CONFIRMED",
                force ? "Operator authorized settlement after verified delivery" : "Buyer authorized settlement");
    }

    @Transactional(readOnly = true)
    public Tracking tracking(SessionIdentity caller, long id, boolean admin) {
        long actor = access.require(caller, admin ? "orders.view_all" : "order.track");
        var parties = scope.get(id, false);
        if (!admin && !parties.involves(actor)) throw ApiProblem.missing();
        var order = rows.managed(id, false);
        var work = dispatches.find(id);
        return new Tracking(id, parties.status(), order != null && order.cancelRequestedAt() != null, disputes.held(id),
                work == null ? null : work.acceptedAt(), work == null ? null : work.pickedUpAt(),
                work == null ? null : work.blockedAt(), work == null ? null : work.deathAt(),
                work == null ? null : work.location(), work != null && dispatches.fresh(work),
                order == null || order.deliveredPoint() == null ? null : points.find(order.deliveredPoint()));
    }

    @Transactional(readOnly = true)
    public Logistics logistics(SessionIdentity caller, long id) {
        long actor = access.require(caller, "orders.view_all");
        scope.get(id, false);
        return new Logistics(dispatches.find(id), access.permitted(actor, "inventory.view") ? warehouses.works(id) : List.of());
    }

    public void verifyClearedIntake(SessionIdentity caller, long id) {
        access.require(caller, "orders.view_all");
        long actor = access.require(caller, "warehouse.manage");
        var order = managed(id, true);
        if (order.route() != Route.PLAYER_TO_WAREHOUSE || order.status() != Status.COMPLETED) {
            throw ApiProblem.conflict("no_intake_remainder");
        }
        warehouses.verifyClearedIntake(id, actor);
    }

    @Transactional(readOnly = true)
    public List<Long> due() { return rows.due(clock.instant(), 100); }

    /** One order at a time; a malformed integration result cannot stop other orders from progressing. */
    public void advance(long id) {
        var order = rows.managed(id, true);
        if (order == null) return;
        rows.checkAgain(id, clock.instant().plus(delay));
        switch (order.status()) {
            case AWAITING_PAYMENT -> collected(order, false);
            case QUEUED -> prepare(order, false);
            case DISPATCHED, ASSIGNED, IN_TRANSIT, WAITING_RECIPIENT, RECOVERING -> transport(order, dispatches.find(id));
            case CANCELLING -> cancelling(order);
            case RESTOCKING -> restocked(order);
            case INTAKE -> intaken(order);
            case SETTLING -> settle(order);
            case CARGO_LOST -> {
                if (order.paidRoute()) settle(order);
                else if (!disputes.held(id)) advanceTo(order, Status.CANCELLED, "Intake closed after verified loss");
            }
            default -> { /* Waiting for a player/operator, unmanaged legacy data, or already closed. */ }
        }
    }

    /** Lock tasks outside the order transition to avoid inverting event-handler lock order. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void sendCancellationRequests() {
        dispatches.sendCancellationRequests();
        rows.collectionCancellations(50).forEach(tasks::requestCancellation);
    }

    private void collected(Managed order, boolean cancel) {
        var receipt = payments.operation(order.id(), Kind.COLLECT);
        if (receipt == null || receipt.state() == State.SUBMITTED) return;
        if (receipt.state() == State.CONFIRMED) {
            rows.paid(order.id(), receipt.occurredAt());
            if (cancel) prepare(order, true);
            else advanceTo(order, Status.QUEUED, "Matching payment verified");
        } else {
            if (order.usesWarehouse()) warehouses.release(order.id());
            advanceTo(order, Status.CANCELLED, "No qualifying payment");
        }
    }

    private void cancelling(Managed order) {
        var work = dispatches.find(order.id());
        if (work != null) {
            transport(order, work);
        } else if (order.paidRoute() && order.paidAt() == null) {
            collected(order, true);
        } else {
            prepare(order, true);
        }
    }

    private void prepare(Managed order, boolean cancel) {
        long id = order.id();
        var pickup = points.find(order.pickupId());
        var dropoff = points.find(order.dropoffId());
        if (order.usesWarehouse()) {
            var allocation = warehouses.work(id, WorkKind.ALLOCATE);
            if (allocation == null) {
                if (cancel) cancelWithoutCargoMovement(order, Plan.CANCEL);
                else warehouses.allocateParcel(id);
                return;
            }
            if (allocation.needsReview()) {
                cancelWithoutCargoMovement(order, Plan.CANCEL);
                return;
            }
            if (!allocation.confirmed()) return;
            var parcel = warehouses.parcel(id);
            if (parcel == null) {
                review(order, "Warehouse parcel is unavailable");
                return;
            }
            if (order.route() == Route.PLAYER_TO_WAREHOUSE) {
                if (cancel || parcel.equals(pickup)) {
                    cancelWithoutCargoMovement(order, Plan.CANCEL);
                    return;
                }
                dropoff = parcel;
            } else {
                var load = warehouses.work(id, WorkKind.LOAD);
                if (load == null) {
                    if (cancel || parcel.equals(dropoff)) cancelWithoutCargoMovement(order, Plan.CANCEL);
                    else warehouses.load(id);
                    return;
                }
                if (load.needsReview()) {
                    if ("CONSUMED".equals(warehouses.reservation(id).state())) restock(order, Plan.CANCEL);
                    else review(order, "Loading outcome is unresolved");
                    return;
                }
                if (!load.confirmed()) return;
                if (cancel) {
                    restock(order, Plan.CANCEL);
                    return;
                }
                pickup = parcel;
            }
        } else if (cancel) {
            cancelWithoutCargoMovement(order, Plan.CANCEL);
            return;
        }

        var allocationId = order.usesWarehouse() ? warehouses.work(id, WorkKind.ALLOCATE).taskId() : null;
        var delivery = new TransportParcel.Delivery(rows.manifest(id),
                order.route() == Route.WAREHOUSE_TO_PLAYER ? allocationId : null,
                order.route() == Route.PLAYER_TO_WAREHOUSE ? allocationId : null, order.purchaseAtPickup());
        if (dispatches.submit(id, pickup, dropoff, false, delivery)) {
            advanceTo(order, Status.DISPATCHED, "Courier work enqueued with a live dispatch slot");
        }
    }

    private void transport(Managed order, Dispatch dispatch) {
        if (dispatch == null) {
            review(order, "Dispatch link is missing");
            return;
        }
        // Dispatches persists only request-bound proof. Later custody problems do not undo the buyout.
        boolean acquired = order.purchaseAtPickup() && dispatch.pickupProof() != null;
        if (acquired && order.goods().signum() > 0 && payments.operation(order.id(), Kind.INTAKE) == null) {
            payments.intake(order.id(), order.goods());
        }
        if (!dispatch.terminal()) {
            if (order.status() == Status.CANCELLING) return;
            var state = dispatch.deathAt() != null ? Status.RECOVERING : dispatch.blockedAt() != null ? Status.WAITING_RECIPIENT
                    : dispatch.pickedUpAt() != null ? Status.IN_TRANSIT : dispatch.acceptedAt() != null ? Status.ASSIGNED : Status.DISPATCHED;
            advanceTo(order, state, "Courier observation recorded");
            return;
        }
        long id = order.id();
        WorldPoint pickup = order.route() == Route.WAREHOUSE_TO_PLAYER ? warehouses.parcel(id) : points.find(order.pickupId());
        WorldPoint dropoff = order.route() == Route.PLAYER_TO_WAREHOUSE ? warehouses.parcel(id) : points.find(order.dropoffId());
        var outcome = CustodyEvidence.verify(dispatch, pickup, dropoff, order.paidRoute(), order.cancelRequestedAt() != null,
                order.route() == Route.PLAYER_TO_WAREHOUSE && !order.purchaseAtPickup() ? null : rows.manifest(id));
        switch (outcome) {
            case DELIVERED -> {
                if (order.purchaseAtPickup() && !acquired) review(order, "Intake delivery has no verified purchase pickup");
                else delivered(order, dispatch.report().container());
            }
            case NOT_PICKED_UP -> {
                if (order.route() == Route.WAREHOUSE_TO_PLAYER) restock(order, Plan.CANCEL);
                else cancelWithoutCargoMovement(order, Plan.CANCEL);
            }
            case EMPTY_PICKUP -> {
                if (order.route() == Route.WAREHOUSE_TO_PLAYER) review(order, "Parcel was loaded but pickup was reported empty");
                else cancelWithoutCargoMovement(order, Plan.EMPTY_PICKUP);
            }
            case RETURNED -> {
                var plan = dispatch.report().reason() == Reason.BLOCKED_DROPOFF ? Plan.BLOCKED_RETURN : Plan.CANCEL;
                if (order.route() == Route.WAREHOUSE_TO_PLAYER) restock(order, plan);
                else if (acquired) {
                    warehouses.release(id);
                    warehouses.clearParcel(id);
                    review(order, "Goods purchased at pickup were returned; reconcile the existing purchase");
                } else cancelWithoutCargoMovement(order, plan);
            }
            case LOST -> lost(order);
            case UNRESOLVED -> review(order, "Courier could not establish complete parcel custody");
        }
    }

    private void delivered(Managed order, WorldPoint actual) {
        long id = order.id();
        rows.delivered(id, points.save(actual));
        switch (order.route()) {
            case WAREHOUSE_TO_PLAYER -> {
                warehouses.releaseReturnSpace(id);
                warehouses.clearParcel(id);
                advanceTo(order, Status.DELIVERED, "Warehouse delivery verified; buyer receipt required");
            }
            case PLAYER_TO_WAREHOUSE -> {
                warehouses.unload(id, true);
                advanceTo(order, Status.INTAKE, "Waiting for supervisor to verify warehouse intake");
            }
            case PLAYER_TO_PLAYER -> advanceTo(order, Status.DELIVERED, "Delivery verified; buyer receipt required");
        }
    }

    private void lost(Managed order) {
        long id = order.id();
        if (order.route() == Route.WAREHOUSE_TO_PLAYER) warehouses.recordOutboundLoss(id);
        if (order.route() == Route.PLAYER_TO_WAREHOUSE) warehouses.release(id);
        if (order.usesWarehouse()) warehouses.clearParcel(id);
        operations.report(id, "DISCREPANCY", "HIGH", "Courier verified complete and irrecoverable cargo loss");
        plan(order, Plan.LOSS, Status.CARGO_LOST, "Complete cargo loss verified");
    }

    private void restock(Managed order, Plan plan) {
        warehouses.unload(order.id(), false);
        plan(order, plan, Status.RESTOCKING, "Warehouse must verify cargo back in storage");
    }

    private void restocked(Managed order) {
        var work = warehouses.work(order.id(), WorkKind.RESTOCK);
        if (work == null || work.needsReview()) review(order, "Full warehouse restock not established");
        else if (work.confirmed()) advanceTo(order, Status.SETTLING, "Returned parcel verified in warehouse stock");
    }

    private void intaken(Managed order) {
        var work = warehouses.work(order.id(), WorkKind.INTAKE);
        if (work == null || work.needsReview()) review(order, "Warehouse intake requires review");
        else if (work.confirmed()) advanceTo(order, Status.COMPLETED, "Supervisor verified warehouse intake");
    }

    private void cancelWithoutCargoMovement(Managed order, Plan plan) {
        long id = order.id();
        if (order.usesWarehouse()) {
            warehouses.release(id);
            warehouses.clearParcel(id);
        }
        if (order.paidRoute()) plan(order, plan, Status.SETTLING, "Cancellation verified; refund pending");
        else advanceTo(order, Status.CANCELLED, "No warehouse purchase was made");
    }

    private void settle(Managed order) {
        long id = order.id();
        if (!order.paidRoute() || order.plan() == null) return;
        boolean complete = order.plan() == Plan.COMPLETE;
        var kind = complete ? Kind.RELEASE : Kind.REFUND;
        var operation = payments.operation(id, kind);
        if (operation == null) {
            if (disputes.held(id)) return;
            if (complete) payments.release(id, order.goods());
            else {
                boolean feeRetained = order.route() == Route.PLAYER_TO_PLAYER
                        && (order.plan() == Plan.BLOCKED_RETURN || order.plan() == Plan.EMPTY_PICKUP);
                payments.refund(id, feeRetained ? order.goods() : order.total());
                if (order.plan() == Plan.LOSS) disputes.automaticLoss(id, payments.operation(id, Kind.REFUND));
            }
            return;
        }
        if (operation.state() == State.CONFIRMED) {
            advanceTo(order, complete ? Status.COMPLETED : Status.CANCELLED, complete ? "Settlement verified" : "Refund verified");
        } else if (operation.state() != State.SUBMITTED) {
            review(order, "Settlement requires external financial reconciliation");
        }
    }

    private void plan(Managed order, Plan plan, Status state, String reason) {
        rows.plan(order.id(), plan);
        advanceTo(order, state, reason);
    }

    private void review(Managed order, String reason) {
        advanceTo(order, Status.REVIEW, reason);
        operations.report(order.id(), "INVALID_ORDER_STATE", "HIGH", reason);
    }

    /** Call under the order lock; player messages contain status and IDs only. */
    private void advanceTo(Managed order, Status state, String reason) {
        if (order.status() == state) return;
        rows.move(order.id(), state, reason);
        String text = "Order " + order.id() + " is " + state;
        users.notify(order.buyer(), "ORDER", text);
        if (order.seller() != null && order.seller() != order.buyer()) users.notify(order.seller(), "ORDER", text);
    }

    private Managed owned(long id, long actor) {
        var order = managed(id, true);
        if (!order.involves(actor)) throw ApiProblem.missing();
        return order;
    }

    private Managed managed(long id, boolean lock) {
        var order = rows.managed(id, lock);
        if (order == null) throw ApiProblem.missing();
        return order;
    }
}
