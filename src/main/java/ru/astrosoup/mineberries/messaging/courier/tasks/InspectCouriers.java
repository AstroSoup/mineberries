package ru.astrosoup.mineberries.messaging.courier.tasks;

import java.util.UUID;

import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.annotations.Task;
import ru.astrosoup.mineberries.messaging.courier.results.CourierRegistryResult;

/** Requests a full, current sample of B's live courier registry. */
@Task("courier.inspect_registry")
public class InspectCouriers extends AbstractTask<CourierRegistryResult> {
    public InspectCouriers() { this(UUID.randomUUID()); }
    public InspectCouriers(UUID id) { super(id); }
}
