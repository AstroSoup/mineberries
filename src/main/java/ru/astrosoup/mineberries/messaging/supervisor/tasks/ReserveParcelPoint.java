package ru.astrosoup.mineberries.messaging.supervisor.tasks;

import java.util.UUID;

import lombok.Getter;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.supervisor.results.ParcelPointReserved;

/** Requests an exclusive empty warehouse parcel container using the task UUID as its identity. */
@Task("supervisor.reserve_parcel_point")
@Getter
public class ReserveParcelPoint extends AbstractTask<ParcelPointReserved> {
    @Property private final long warehouseId;
    @Property private final int minimumSlots;
    @Property(optional = true) private final Boolean reusable;

    public ReserveParcelPoint(long warehouseId, int minimumSlots) {
        this(UUID.randomUUID(), warehouseId, minimumSlots);
    }

    public ReserveParcelPoint(UUID id, long warehouseId, int minimumSlots) {
        this(id, warehouseId, minimumSlots, null);
    }

    public ReserveParcelPoint(long warehouseId, int minimumSlots, boolean reusable) {
        this(UUID.randomUUID(), warehouseId, minimumSlots, reusable);
    }

    public ReserveParcelPoint(UUID id, long warehouseId, int minimumSlots, Boolean reusable) {
        super(id);
        this.warehouseId = DomainPreconditions.positive(warehouseId, "warehouseId");
        this.minimumSlots = DomainPreconditions.positive(minimumSlots, "minimumSlots");
        this.reusable = Boolean.TRUE.equals(reusable) ? true : null;
    }

    @Override public int schemaVersion() { return reusable == null ? 1 : 2; }
}
