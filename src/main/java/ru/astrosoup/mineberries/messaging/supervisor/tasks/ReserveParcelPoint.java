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

    public ReserveParcelPoint(long warehouseId, int minimumSlots) {
        this(UUID.randomUUID(), warehouseId, minimumSlots);
    }

    public ReserveParcelPoint(UUID id, long warehouseId, int minimumSlots) {
        super(id);
        this.warehouseId = DomainPreconditions.positive(warehouseId, "warehouseId");
        this.minimumSlots = DomainPreconditions.positive(minimumSlots, "minimumSlots");
    }
}
