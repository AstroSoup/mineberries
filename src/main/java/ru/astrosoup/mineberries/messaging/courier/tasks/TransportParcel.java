package ru.astrosoup.mineberries.messaging.courier.tasks;

import java.util.List;
import java.util.UUID;

import lombok.Getter;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.courier.model.ParcelPickupProof;
import ru.astrosoup.mineberries.messaging.courier.results.ParcelTransportResult;

/** Transports a parcel and requires explicit terminal evidence of its custody. */
@Task("courier.transport_parcel")
@Getter
public class TransportParcel extends AbstractTask<ParcelTransportResult> {
    @Property private final long orderId;
    @Property private final WorldPoint pickupContainer;
    @Property private final WorldPoint dropoffContainer;
    @Property private final boolean allowFallback;
    @Property(optional = true) private final Delivery delivery;

    public TransportParcel(long orderId, WorldPoint pickupContainer, WorldPoint dropoffContainer, boolean allowFallback) {
        this(UUID.randomUUID(), orderId, pickupContainer, dropoffContainer, allowFallback);
    }

    public TransportParcel(UUID id, long orderId, WorldPoint pickupContainer, WorldPoint dropoffContainer, boolean allowFallback) {
        this(id, orderId, pickupContainer, dropoffContainer, allowFallback, null);
    }

    public TransportParcel(long orderId, WorldPoint pickupContainer, WorldPoint dropoffContainer, boolean allowFallback, Delivery delivery) {
        this(UUID.randomUUID(), orderId, pickupContainer, dropoffContainer, allowFallback, delivery);
    }

    public TransportParcel(UUID id, long orderId, WorldPoint pickupContainer, WorldPoint dropoffContainer,
                           boolean allowFallback, Delivery delivery) {
        super(id);
        this.orderId = DomainPreconditions.positive(orderId, "orderId");
        this.pickupContainer = DomainPreconditions.nonNull(pickupContainer, "pickupContainer");
        this.dropoffContainer = DomainPreconditions.nonNull(dropoffContainer, "dropoffContainer");
        this.allowFallback = allowFallback;
        this.delivery = delivery;
    }

    @Override public int schemaVersion() { return delivery == null ? 1 : 2; }

    public boolean purchasesAtPickup() { return delivery != null && delivery.purchaseAtPickup(); }

    public boolean confirmsPickup(ParcelPickupProof proof) {
        return purchasesAtPickup() && proof != null && proof.orderId() == orderId
                && pickupContainer.equals(proof.container()) && proof.matchesManifest(delivery.items());
    }

    public record Delivery(List<ItemAmount> items, UUID pickupAllocationId, UUID dropoffAllocationId, boolean purchaseAtPickup) {
        public Delivery {
            items = DomainPreconditions.nonEmpty(items, "items");
            if (purchaseAtPickup && (pickupAllocationId != null || dropoffAllocationId == null)) {
                throw new IllegalArgumentException("Pickup purchase requires a player origin and a warehouse destination");
            }
        }
    }
}
