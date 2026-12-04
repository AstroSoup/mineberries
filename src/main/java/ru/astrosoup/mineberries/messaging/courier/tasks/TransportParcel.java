package ru.astrosoup.mineberries.messaging.courier.tasks;

import java.util.UUID;

import lombok.Getter;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult;

/** Transports a parcel and requires explicit terminal evidence of its custody. */
@Task("courier.transport_parcel")
@Getter
public class TransportParcel extends AbstractTask<ParcelTransportResult> {
    @Property private final long orderId;
    @Property private final WorldPoint pickupContainer;
    @Property private final WorldPoint dropoffContainer;
    @Property private final boolean allowFallback;

    public TransportParcel(long orderId, WorldPoint pickupContainer, WorldPoint dropoffContainer, boolean allowFallback) {
        this(UUID.randomUUID(), orderId, pickupContainer, dropoffContainer, allowFallback);
    }

    public TransportParcel(UUID id, long orderId, WorldPoint pickupContainer, WorldPoint dropoffContainer, boolean allowFallback) {
        super(id);
        this.orderId = DomainPreconditions.positive(orderId, "orderId");
        this.pickupContainer = DomainPreconditions.nonNull(pickupContainer, "pickupContainer");
        this.dropoffContainer = DomainPreconditions.nonNull(dropoffContainer, "dropoffContainer");
        this.allowFallback = allowFallback;
    }
}
