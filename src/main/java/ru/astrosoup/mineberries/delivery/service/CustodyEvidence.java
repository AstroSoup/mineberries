package ru.astrosoup.mineberries.delivery.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ru.astrosoup.mineberries.bots.model.BotViews.Dispatch;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult.Disposition;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult.Reason;
import ru.astrosoup.mineberries.support.persistence.Points;
import ru.astrosoup.mineberries.warehouse.service.Catalog;

/** Verifies consistency of physical evidence against the exact task endpoints and applicable manifest. */
final class CustodyEvidence {
    private CustodyEvidence() {}

    static Disposition verify(Dispatch dispatch, WorldPoint pickup, WorldPoint dropoff, boolean acceptsFallback,
                              boolean cancellationRequested, List<ItemAmount> manifest) {
        var report = dispatch.report();
        if (report == null || dispatch.inconsistent() || pickup == null || dropoff == null) return Disposition.UNRESOLVED;
        var picked = quantities(report.pickedUpItems());
        var located = quantities(report.locatedItems());
        boolean whole = !picked.isEmpty() && (manifest == null || picked.equals(quantities(manifest)));
        var at = report.container();
        if (report.usedFallback() && report.disposition() != Disposition.DELIVERED) return Disposition.UNRESOLVED;
        boolean verified = switch (report.disposition()) {
            case EMPTY_PICKUP -> report.reason() == Reason.NONE && pickup.equals(at)
                    && picked.isEmpty() && located.isEmpty() && dispatch.pickedUpAt() == null;
            case NOT_PICKED_UP -> (report.reason() == Reason.NONE || report.reason() == Reason.CANCELLATION && cancellationRequested)
                    && pickup.equals(at) && picked.isEmpty() && located.isEmpty() && dispatch.pickedUpAt() == null;
            case RETURNED -> whole && picked.equals(located) && pickup.equals(at)
                    && (report.reason() == Reason.BLOCKED_DROPOFF || report.reason() == Reason.CANCELLATION && cancellationRequested);
            case LOST -> report.reason() == Reason.NONE && whole && located.isEmpty() && at == null;
            case DELIVERED -> report.reason() == Reason.NONE && whole && picked.equals(located) && Points.storable(at)
                    && (report.usedFallback() ? acceptsFallback && nearby(dropoff, at) && !pickup.equals(at) : dropoff.equals(at));
            case UNRESOLVED -> false;
        };
        return verified ? report.disposition() : Disposition.UNRESOLVED;
    }

    private static boolean nearby(WorldPoint target, WorldPoint candidate) {
        return target.world().equals(candidate.world()) && Math.abs((long) target.x() - candidate.x()) <= 8
                && Math.abs((long) target.y() - candidate.y()) <= 8 && Math.abs((long) target.z() - candidate.z()) <= 8;
    }

    private static Map<Material, Long> quantities(List<ItemAmount> lines) {
        Map<Material, Long> totals = new HashMap<>();
        for (var line : lines) totals.merge(new Material(line.itemId(), Catalog.material(line.material())),
                (long) line.quantity(), Long::sum);
        return totals;
    }

    /** Catalog identity plus normalized material, so a mismatched catalog ID can't establish delivery. */
    private record Material(Long id, String material) {}
}
