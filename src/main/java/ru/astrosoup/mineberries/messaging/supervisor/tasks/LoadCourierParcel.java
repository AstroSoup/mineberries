package ru.astrosoup.mineberries.messaging.supervisor.tasks;

import java.util.List;
import java.util.UUID;

import lombok.Getter;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.supervisor.results.CourierParcelLoadResult;

/**
 * Collects ordered items from warehouse storage and puts them into the courier
 * parcel container so that a courier can take them.
 *
 * <p>A parcel is a dedicated chest or barrel at the warehouse. The supervisor
 * reports both the items it managed to load and any items that were missing.
 */
@Task("supervisor.load_courier_parcel")
@Getter
public class LoadCourierParcel extends AbstractTask<CourierParcelLoadResult> {
    @Property private final long warehouseId;
    @Property private final WorldPoint parcelPoint;
    @Property private final List<ItemAmount> items;
    @Property(optional = true) private final UUID allocationId;

    public LoadCourierParcel(
            long warehouseId,
            WorldPoint parcelPoint,
            List<ItemAmount> items) {
        this(UUID.randomUUID(), warehouseId, parcelPoint, items);
    }

    public LoadCourierParcel(UUID id, long warehouseId, WorldPoint parcelPoint, List<ItemAmount> items) {
        this(id, warehouseId, parcelPoint, items, null);
    }

    public LoadCourierParcel(long warehouseId, WorldPoint parcelPoint, List<ItemAmount> items, UUID allocationId) {
        this(UUID.randomUUID(), warehouseId, parcelPoint, items, allocationId);
    }

    public LoadCourierParcel(UUID id, long warehouseId, WorldPoint parcelPoint, List<ItemAmount> items, UUID allocationId) {
        super(id);
        this.warehouseId = DomainPreconditions.positive(warehouseId, "warehouseId");
        this.parcelPoint = DomainPreconditions.nonNull(parcelPoint, "parcelPoint");
        this.items = DomainPreconditions.nonEmpty(items, "items");
        this.allocationId = allocationId;
    }

    @Override public int schemaVersion() { return allocationId == null ? 1 : 2; }
}
