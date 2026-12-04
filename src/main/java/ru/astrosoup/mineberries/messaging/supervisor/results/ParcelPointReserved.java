package ru.astrosoup.mineberries.messaging.supervisor.results;

import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Result;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;

/** Observed location of the parcel container reserved by the supervisor. */
@Result("supervisor.reserve_parcel_point.result")
public record ParcelPointReserved(@Property long warehouseId, @Property WorldPoint parcelPoint) {
    public ParcelPointReserved {
        DomainPreconditions.positive(warehouseId, "warehouseId");
        DomainPreconditions.nonNull(parcelPoint, "parcelPoint");
    }
}
