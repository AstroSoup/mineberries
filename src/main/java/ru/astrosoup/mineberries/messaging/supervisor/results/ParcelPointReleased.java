package ru.astrosoup.mineberries.messaging.supervisor.results;

import java.util.UUID;

import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Result;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;

/** Confirms that the supervisor verified the parcel is empty and released its reservation. */
@Result("supervisor.release_parcel_point.result")
public record ParcelPointReleased(@Property UUID allocationId) {
    public ParcelPointReleased {
        DomainPreconditions.nonNull(allocationId, "allocationId");
    }
}
