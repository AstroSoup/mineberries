package ru.astrosoup.mineberries.bots.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.bots.model.BotViews.Courier;
import ru.astrosoup.mineberries.bots.persistence.CourierStore;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.TaskState;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Action;
import ru.astrosoup.mineberries.messaging.courier.tasks.InspectCouriers;
import ru.astrosoup.mineberries.messaging.courier.tasks.ManageCourier;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.service.Access;

/** Local courier administration and fail-closed read-only sampling of Service B readiness. */
@Service
@Transactional
public class Couriers {
    private final CourierStore rows;
    private final Access access;
    private final Operations operations;
    private final TaskManager tasks;
    private final CourierCredentials credentials;
    private final Clock clock;
    private final Duration freshness;

    Couriers(CourierStore rows, Access access, Operations operations, TaskManager tasks, CourierCredentials credentials,
            Clock clock, @Value("${mineberries.courier.freshness:25s}") Duration freshness) {
        if (freshness.isZero() || freshness.isNegative()) throw new IllegalArgumentException("Invalid courier freshness");
        this.rows = rows;
        this.access = access;
        this.operations = operations;
        this.tasks = tasks;
        this.credentials = credentials;
        this.clock = clock;
        this.freshness = freshness;
    }

    @PostConstruct
    void attach() {
        tasks.reattach(ManageCourier.class, this::configured);
        tasks.reattach(InspectCouriers.class, this::sampled);
    }

    @Transactional(readOnly = true)
    public List<Courier> list(SessionIdentity caller, long after, int limit) {
        access.require(caller, "courier.view");
        if (after < 0) throw ApiProblem.invalid();
        return rows.list(after, ApiProblem.limit(limit), cutoff());
    }

    public long add(SessionIdentity caller, String nickname, String password) {
        long actor = access.require(caller, "courier.create");
        if (nickname == null || !nickname.matches("[A-Za-z0-9_]{3,16}")) throw ApiProblem.invalid();
        var old = rows.byName(nickname, true);
        if (old != null && !old.state().equals("UNCONFIGURED")) throw ApiProblem.conflict("courier_already_known");
        var id = UUID.randomUUID();
        var task = new ManageCourier(id, old == null ? nickname : old.nickname(), Action.REGISTER, credentials.encrypt(id, password));
        long courier;
        if (old == null) courier = rows.add(nickname, actor, id);
        else {
            courier = old.id();
            rows.request(courier, true, "PENDING", id);
        }
        tasks.submit(task);
        operations.audit(actor, null, "COURIER_REGISTER_REQUESTED", "Courier " + courier + " registration requested");
        return courier;
    }

    public void drain(SessionIdentity caller, long courier) {
        long actor = access.require(caller, "courier.deactivate");
        var entry = rows.entry(courier);
        if (entry == null) throw ApiProblem.missing();
        if (entry.state().equals("PENDING")) throw ApiProblem.conflict("courier_registration_pending");
        if (!entry.active()) return;
        var task = new ManageCourier(UUID.randomUUID(), entry.nickname(), Action.DRAIN, null);
        rows.request(courier, false, "DRAINING", task.id());
        tasks.submit(task);
        operations.audit(actor, null, "COURIER_DRAIN_REQUESTED", "Courier " + courier + " drain requested");
    }

    /** One read-only work item can be outstanding, including after A or B restarts. */
    public void poll() {
        if (!rows.monitoringNeeded()) return;
        var poll = rows.lockPoll();
        // Only a read-only sample can be superseded. A lost request cannot stop monitoring forever.
        if (poll.taskId() != null && poll.requestedAt().plus(freshness.multipliedBy(2)).isAfter(clock.instant())) return;
        if (poll.taskId() != null) operations.report(null, "SYNC_ERROR", "MEDIUM", "Courier readiness sample did not arrive");
        var task = new InspectCouriers();
        rows.startPoll(task.id(), clock.instant());
        tasks.submit(task);
    }

    Instant cutoff() { return clock.instant().minus(freshness); }

    private void configured(ManageCourier task) {
        if (!task.state().isTerminal()) return;
        var entry = rows.command(task.id());
        if (entry == null || !(entry.state().equals("PENDING") || entry.state().equals("DRAINING"))) return;
        if (task.state() == TaskState.COMPLETED) {
            var result = task.result().join();
            if (result.nickname().equalsIgnoreCase(entry.nickname()) && result.action() == task.getAction()) {
                rows.confirm(entry.id(), result.action() == Action.REGISTER ? "REGISTERED" : "DRAINED");
                return;
            }
        }
        rows.confirm(entry.id(), "REVIEW");
        operations.report(null, "SYNC_ERROR", "HIGH", "Courier configuration unconfirmed for courier " + entry.id());
    }

    private void sampled(InspectCouriers task) {
        if (!task.state().isTerminal()) return;
        var poll = rows.lockPoll();
        if (!task.id().equals(poll.taskId())) return;
        if (task.state() != TaskState.COMPLETED) {
            rows.finishPoll(null);
            return;
        }
        var result = task.result().join();
        Instant at = result.observedAt();
        var seen = new HashSet<String>();
        if (at.isBefore(poll.requestedAt().minusSeconds(5)) || at.isAfter(clock.instant().plusSeconds(5))
                || poll.observedAt() != null && !at.isAfter(poll.observedAt())
                || result.couriers().stream().anyMatch(sample -> !seen.add(sample.nickname().toLowerCase(Locale.ROOT)))) {
            rows.finishPoll(null);
            operations.report(null, "SYNC_ERROR", "MEDIUM", "Courier registry returned an invalid observation");
            return;
        }
        rows.beginSnapshot(at);
        result.couriers().forEach(sample -> rows.observe(sample.nickname(), sample.state(), at, sample.position()));
        rows.finishPoll(at);
    }
}
