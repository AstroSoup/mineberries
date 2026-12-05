package ru.astrosoup.mineberries.bots.model;

import java.time.Instant;
import java.util.UUID;

import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Live;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Position;
import ru.astrosoup.mineberries.messaging.courier.model.ParcelPickupProof;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult;

/** Courier administration and order-scoped observations, with no credential data. */
public final class BotViews {
    private BotViews() {}

    /** A timestamped physical observation. Freshness is independent of observed position. */
    public record Location(Position position, Instant observedAt) {}

    /** A managed courier and its last known readiness and position. */
    public record Courier(long courierId, String nickname, String registration, boolean active, Live reported,
                          Instant reportedAt, boolean ready, boolean working, Location location) {}

    /** Durable dispatch of one order, including milestones independent of the last progress string. */
    public record Dispatch(UUID taskId, long orderId, String courier, Instant startedAt, Instant acceptedAt,
                           Instant pickedUpAt, Instant blockedAt, Instant deathAt, Location location,
                           Instant terminalAt, ParcelTransportResult report, boolean inconsistent, ParcelPickupProof pickupProof) {
        public boolean terminal() { return terminalAt != null; }
    }

    /** A scoped REST projection for participant tracking; it never includes another order's position. */
    public record Tracking(long orderId, String state, boolean cancellationRequested, boolean disputeHold, Instant acceptedAt,
                           Instant pickedUpAt, Instant blockedAt, Instant deathAt, Location location,
                           boolean live, ru.astrosoup.mineberries.messaging.common.domain.WorldPoint deliveredContainer) {}
}
