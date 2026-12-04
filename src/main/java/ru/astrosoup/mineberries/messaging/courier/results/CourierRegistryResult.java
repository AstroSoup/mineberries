package ru.astrosoup.mineberries.messaging.courier.results;

import java.time.Instant;
import java.util.List;

import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Result;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Sample;

/** Timestamped readiness sample, including last physically observed positions only when current. */
@Result("courier.inspect_registry.result")
public record CourierRegistryResult(@Property Instant observedAt, @Property List<Sample> couriers) {
    public CourierRegistryResult {
        DomainPreconditions.nonNull(observedAt, "observedAt");
        couriers = DomainPreconditions.copy(couriers, "couriers");
        if (couriers.size() > 2000) throw new IllegalArgumentException("Courier sample is too large");
    }
}
