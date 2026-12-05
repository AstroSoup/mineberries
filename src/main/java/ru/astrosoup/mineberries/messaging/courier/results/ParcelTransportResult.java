package ru.astrosoup.mineberries.messaging.courier.results;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import ru.astrosoup.mineberries.messaging.common.annotations.Property;
import ru.astrosoup.mineberries.messaging.common.annotations.Result;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.courier.model.ParcelPickupProof;

/** The courier's complete evidence of what was picked up and where it physically ended up. */
@Result("courier.transport_parcel.result")
public record ParcelTransportResult(@Property long orderId, @Property String courierNickname,
        @Property Disposition disposition, @Property Reason reason, @Property WorldPoint container,
        @Property boolean usedFallback, @Property List<ItemAmount> pickedUpItems,
        @Property List<ItemAmount> locatedItems, @Property Instant finishedAt,
        @Property(optional = true) @JsonInclude(JsonInclude.Include.NON_NULL) ParcelPickupProof pickup) {
    public ParcelTransportResult(long orderId, String nickname, Disposition disposition, Reason reason, WorldPoint container,
                                 boolean usedFallback, List<ItemAmount> pickedUp, List<ItemAmount> located, Instant at) {
        this(orderId, nickname, disposition, reason, container, usedFallback, pickedUp, located, at, null);
    }

    public ParcelTransportResult {
        DomainPreconditions.positive(orderId, "orderId");
        DomainPreconditions.nonNull(disposition, "disposition");
        DomainPreconditions.nonNull(reason, "reason");
        if (courierNickname != null || disposition != Disposition.NOT_PICKED_UP || reason != Reason.CANCELLATION) {
            DomainPreconditions.nickname(courierNickname, "courierNickname");
        }
        pickedUpItems = DomainPreconditions.copy(pickedUpItems, "pickedUpItems");
        locatedItems = DomainPreconditions.copy(locatedItems, "locatedItems");
        DomainPreconditions.nonNull(finishedAt, "finishedAt");
    }

    /** Physical disposition; incomplete evidence is never treated as full loss. */
    public enum Disposition { DELIVERED, EMPTY_PICKUP, NOT_PICKED_UP, RETURNED, LOST, UNRESOLVED }

    /** Why an otherwise completed courier task returned or did not move cargo. */
    public enum Reason { NONE, BLOCKED_DROPOFF, CANCELLATION }
}
