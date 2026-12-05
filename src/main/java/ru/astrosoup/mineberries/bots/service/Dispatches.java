package ru.astrosoup.mineberries.bots.service;

import java.time.Clock;
import java.time.Instant;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.bots.model.BotViews.Dispatch;
import ru.astrosoup.mineberries.bots.persistence.CourierStore;
import ru.astrosoup.mineberries.bots.persistence.DispatchStore;
import ru.astrosoup.mineberries.bots.persistence.DispatchStore.Milestone;
import ru.astrosoup.mineberries.messaging.common.TaskEvent;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.TaskState;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Position;
import ru.astrosoup.mineberries.messaging.courier.model.ParcelPickupProof;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult.Disposition;
import ru.astrosoup.mineberries.messaging.courier.tasks.TransportParcel;
import ru.astrosoup.mineberries.moderation.service.Operations;

/** Owns courier work and physical telemetry while Delivery owns order transitions and money rules. */
@Service
public class Dispatches {
    private final CourierStore couriers;
    private final Couriers registry;
    private final DispatchStore rows;
    private final TaskManager tasks;
    private final Operations operations;
    private final Clock clock;
    private final int budget;

    Dispatches(CourierStore couriers, Couriers registry, DispatchStore rows, TaskManager tasks, Operations operations,
               Clock clock, @Value("${mineberries.delivery.dispatch-slots:16}") int capacity) {
        if (capacity < 1 || capacity > 10000) throw new IllegalArgumentException("Invalid dispatch capacity");
        this.couriers = couriers;
        this.registry = registry;
        this.rows = rows;
        this.tasks = tasks;
        this.operations = operations;
        this.clock = clock;
        budget = Math.max(1, capacity * 80 / 100);
    }

    @PostConstruct
    void attach() {
        tasks.observe(TransportParcel.class, this::observed);
        tasks.reattach(TransportParcel.class, this::finished);
    }

    /** Atomically claims an A-side dispatch slot if a currently ready courier can take it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean submit(long order, WorldPoint pickup, WorldPoint dropoff, boolean fallback, TransportParcel.Delivery delivery) {
        rows.serializeNewDispatch();
        if (rows.byOrder(order) != null) return true;
        if (rows.active(false) >= budget || couriers.ready(registry.cutoff()) <= rows.active(true)) return false;
        var task = new TransportParcel(order, pickup, dropoff, fallback, delivery);
        rows.add(order, task.id(), clock.instant());
        tasks.submit(task);
        return true;
    }

    @Transactional(readOnly = true)
    public Dispatch find(long order) { return rows.byOrder(order); }

    public boolean fresh(Dispatch work) {
        return !work.terminal() && work.location() != null && !work.location().observedAt().isBefore(registry.cutoff());
    }

    /** Called without an order lock: messaging takes the task lock before it projects courier events. */
    public void sendCancellationRequests() {
        rows.cancellations(50).forEach(tasks::requestCancellation);
    }

    private void observed(TaskManager.Observation observation) {
        var work = rows.lockTask(observation.taskId());
        if (work == null || work.terminal() || !plausible(work, observation.occurredAt())) return;
        var task = (TransportParcel) observation.request();
        switch (observation.event()) {
            case TaskEvent.Accepted<Object> accepted -> assign(work, accepted.bot(), observation.occurredAt());
            case TaskEvent.Progress<Object> progress -> {
                var stage = progress.progress().stage();
                var at = observation.occurredAt();
                switch (stage) {
                    case "PICKUP1" -> {
                        if (!task.purchasesAtPickup()) rows.mark(work.taskId(), Milestone.PICKUP, at);
                    }
                    case "PICKUP2" -> {
                        var proof = progress.progress().pickup();
                        if (task.confirmsPickup(proof) && plausiblePickup(work, proof, at)
                                && proof.courierNickname().equalsIgnoreCase(work.courier())) {
                            rows.pickupProof(work.taskId(), proof);
                        }
                    }
                    case "BLOCKED1" -> rows.mark(work.taskId(), Milestone.BLOCKED, at);
                    case "DEATH1" -> {
                        if (rows.mark(work.taskId(), Milestone.DEATH, at)) {
                            operations.report(work.orderId(), "COURIER_DEATH", "HIGH", "Courier death reported; custody not resolved");
                        }
                    }
                    default -> {
                        var position = parsePosition(stage);
                        if (position != null) rows.position(work.taskId(), position, at);
                    }
                }
            }
            default -> { /* The manager invokes this observer only for nonterminal events. */ }
        }
    }

    private void finished(TransportParcel task) {
        if (!task.state().isTerminal()) return;
        var work = rows.lockTask(task.id());
        if (work == null || work.terminal()) return;
        var result = task.state() == TaskState.COMPLETED ? task.result().join() : null;
        boolean invalid = result != null && (result.orderId() != work.orderId() || !plausible(work, result.finishedAt()));
        if (result != null && !invalid) {
            invalid = result.courierNickname() == null ? work.courier() != null || work.pickedUpAt() != null
                    : !assign(work, result.courierNickname(), null);
            var proof = result.pickup();
            if (!invalid && task.confirmsPickup(proof) && plausiblePickup(work, proof, result.finishedAt())
                    && proof.courierNickname().equalsIgnoreCase(result.courierNickname())
                    && result.disposition() != Disposition.NOT_PICKED_UP && result.disposition() != Disposition.EMPTY_PICKUP
                    && proof.matchesManifest(result.pickedUpItems())) {
                rows.pickupProof(work.taskId(), proof);
            }
        }
        if (work.courier() != null) couriers.invalidateReady(work.courier());
        rows.finish(work.taskId(), clock.instant(), result, invalid);
    }

    private boolean assign(Dispatch work, String bot, Instant at) {
        if (work.courier() != null && !work.courier().equalsIgnoreCase(bot)) {
            rows.assigned(work.taskId(), null, null, at, true);
            return false;
        }
        var courier = couriers.byName(bot, true);
        boolean bad = courier == null || !courier.known();
        // B releases an account after its terminal observation is durable. If that observation
        // is still in transit, keep the nickname but don't claim a second local active slot.
        boolean occupied = !bad && rows.alreadyWorking(courier.id(), work.orderId());
        rows.assigned(work.taskId(), bot, bad || occupied ? null : courier.id(), at, bad);
        if (!bad) couriers.invalidateReady(bot);
        return !bad;
    }

    private boolean plausible(Dispatch dispatch, Instant at) {
        return !at.isBefore(dispatch.startedAt().minusSeconds(5)) && !at.isAfter(clock.instant().plusSeconds(5));
    }

    private boolean plausiblePickup(Dispatch dispatch, ParcelPickupProof proof, Instant eventAt) {
        return !dispatch.inconsistent() && plausible(dispatch, proof.observedAt())
                && (dispatch.acceptedAt() == null || !proof.observedAt().isBefore(dispatch.acceptedAt()))
                && !proof.observedAt().isAfter(eventAt);
    }

    private static Position parsePosition(String stage) {
        if (!stage.startsWith("POS1|")) return null;
        var parts = stage.split("\\|", -1);
        if (parts.length != 5) return null;
        for (int i = 1; i < 4; i++) if (!parts[i].matches("-?[0-9]+(\\.[0-9]+)?")) return null;
        try {
            return new Position(parts[4], Double.parseDouble(parts[1]), Double.parseDouble(parts[2]), Double.parseDouble(parts[3]));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
