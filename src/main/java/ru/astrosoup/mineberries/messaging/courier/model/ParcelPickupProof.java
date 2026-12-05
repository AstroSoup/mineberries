package ru.astrosoup.mineberries.messaging.courier.model;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;

/** Fresh server readback of a complete P2W pickup on the assigned account. */
public record ParcelPickupProof(long orderId, String courierNickname, WorldPoint container, List<ItemAmount> items,
                                Instant observedAt) {
    public ParcelPickupProof {
        DomainPreconditions.positive(orderId, "orderId");
        DomainPreconditions.nickname(courierNickname, "courierNickname");
        DomainPreconditions.nonNull(container, "container");
        items = DomainPreconditions.nonEmpty(items, "items");
        if (items.size() > 100 || items.stream().anyMatch(line -> line.itemId() == null)) {
            throw new IllegalArgumentException("Pickup proof requires declared catalog items");
        }
        DomainPreconditions.nonNull(observedAt, "observedAt");
    }

    /** Catalog ID, normalized material and quantity must all agree, independent of listing order. */
    public boolean matchesManifest(List<ItemAmount> manifest) {
        return items.size() == manifest.size() && canonical(items).equals(canonical(manifest));
    }

    private static Set<ItemAmount> canonical(List<ItemAmount> lines) {
        return lines.stream().map(line -> {
            var material = line.material().toLowerCase(Locale.ROOT);
            return new ItemAmount(line.itemId(), material.indexOf(':') < 0 ? "minecraft:" + material : material, line.quantity());
        }).collect(Collectors.toUnmodifiableSet());
    }
}
