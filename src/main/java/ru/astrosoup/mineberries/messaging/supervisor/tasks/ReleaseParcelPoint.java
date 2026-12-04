package ru.astrosoup.mineberries.messaging.supervisor.tasks;

import java.util.UUID;

import lombok.Getter;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.supervisor.results.ParcelPointReleased;

/** Requests release of an earlier reservation after the owning workflow is done with it. */
@Task("supervisor.release_parcel_point")
@Getter
public class ReleaseParcelPoint extends AbstractTask<ParcelPointReleased> {
    @Property private final UUID allocationId;

    public ReleaseParcelPoint(UUID allocationId) {
        this(UUID.randomUUID(), allocationId);
    }

    public ReleaseParcelPoint(UUID id, UUID allocationId) {
        super(id);
        this.allocationId = DomainPreconditions.nonNull(allocationId, "allocationId");
    }
}
