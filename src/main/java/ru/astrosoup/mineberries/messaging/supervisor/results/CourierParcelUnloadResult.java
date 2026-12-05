package ru.astrosoup.mineberries.messaging.supervisor.results;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Result;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;

/** Result of emptying a courier parcel into warehouse storage. */
@Result("supervisor.unload_courier_parcel.result")
public record CourierParcelUnloadResult(
        @Property WorldPoint parcelPoint,
        @Property List<ItemAmount> unloadedItems,
        @Property List<ItemAmount> remainingItems,
        @Property Instant unloadedAt,
        @Property(optional = true) @JsonInclude(JsonInclude.Include.NON_NULL) Storage storage) {

    public CourierParcelUnloadResult(WorldPoint point, List<ItemAmount> unloaded, List<ItemAmount> remaining, Instant at) {
        this(point, unloaded, remaining, at, null);
    }

    public CourierParcelUnloadResult {
        parcelPoint = DomainPreconditions.nonNull(parcelPoint, "parcelPoint");
        unloadedItems = DomainPreconditions.copy(unloadedItems, "unloadedItems");
        remainingItems = DomainPreconditions.copy(remainingItems, "remainingItems");
        unloadedAt = DomainPreconditions.nonNull(unloadedAt, "unloadedAt");
    }

    public record Storage(List<ItemAmount> stockedItems, List<ItemAmount> quarantinedItems) {
        public Storage {
            stockedItems = DomainPreconditions.copy(stockedItems, "stockedItems");
            quarantinedItems = DomainPreconditions.copy(quarantinedItems, "quarantinedItems");
        }
    }
}
