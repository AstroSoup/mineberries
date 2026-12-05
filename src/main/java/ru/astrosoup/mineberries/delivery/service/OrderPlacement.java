package ru.astrosoup.mineberries.delivery.service;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.*;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Status;
import ru.astrosoup.mineberries.delivery.persistence.DeliveryStore;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.payments.service.Payments;
import ru.astrosoup.mineberries.support.persistence.Points;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.persistence.UserStore;
import ru.astrosoup.mineberries.users.service.Access;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Line;
import ru.astrosoup.mineberries.warehouse.persistence.CatalogStore;
import ru.astrosoup.mineberries.warehouse.service.Warehouses;
import tools.jackson.databind.ObjectMapper;

/** Validates route-specific input and creates the order, holds, and collection atomically. */
@Service
@Transactional
public class OrderPlacement {
    private final DeliveryStore rows;
    private final Points points;
    private final CatalogStore catalog;
    private final Warehouses warehouses;
    private final Payments payments;
    private final Access access;
    private final UserStore users;
    private final Operations operations;
    private final Clock clock;
    private final ObjectMapper json;
    private final BigDecimal fee;
    private final Set<String> worlds;

    OrderPlacement(DeliveryStore rows, Points points, CatalogStore catalog, Warehouses warehouses, Payments payments,
                   Access access, UserStore users, Operations operations, Clock clock, ObjectMapper json,
                   @Value("${mineberries.delivery.p2p-fee:10.00}") BigDecimal fee,
                   @Value("${mineberries.delivery.worlds:}") String configuredWorlds) {
        this.rows = rows;
        this.points = points;
        this.catalog = catalog;
        this.warehouses = warehouses;
        this.payments = payments;
        this.access = access;
        this.users = users;
        this.operations = operations;
        this.clock = clock;
        this.json = json;
        this.fee = fee.signum() == 0 ? BigDecimal.ZERO : ApiProblem.money(fee);
        this.worlds = Arrays.stream(configuredWorlds.split(",")).map(String::trim).filter(v -> !v.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public Created create(SessionIdentity caller, String key, Create input) {
        if (input == null || input.type() == null || key == null || !key.matches("[A-Za-z0-9._:-]{1,100}")) throw ApiProblem.invalid();
        Route route = input.type();
        long actor = access.require(caller, switch (route) {
            case WAREHOUSE_TO_PLAYER -> "order.create";
            case PLAYER_TO_WAREHOUSE -> "order.intake";
            case PLAYER_TO_PLAYER -> "order.p2p";
        });
        var normalized = canonical(input, actor);
        if (normalized.pickup() != null) validateEndpoint(normalized.pickup());
        if (normalized.dropoff() != null) validateEndpoint(normalized.dropoff());
        long buyer = route == Route.PLAYER_TO_PLAYER ? normalized.buyerId() : actor;
        Long seller = route == Route.WAREHOUSE_TO_PLAYER ? null : actor;
        access.lockActiveAccounts(actor, buyer);
        byte[] digest = digest(normalized);
        var retry = rows.retry(actor, key);
        if (retry != null) {
            if (!MessageDigest.isEqual(retry.digest(), digest)) throw ApiProblem.conflict("idempotency_key_reused");
            return retry.order().view();
        }
        if (route == Route.PLAYER_TO_PLAYER && !access.permitted(buyer, "order.create")) {
            throw ApiProblem.conflict("buyer_unavailable");
        }

        BigDecimal goods = route == Route.PLAYER_TO_PLAYER ? normalized.sellerPrice() : BigDecimal.ZERO;
        List<PricedLine> lines = new ArrayList<>();
        long slots = 0;
        for (var line : normalized.items()) {
            var item = catalog.find(line.itemId(), true, true);
            if (item == null) throw ApiProblem.missing();
            slots += (line.quantity() + (long) item.stackSize() - 1) / item.stackSize();
            var unit = switch (route) {
                case WAREHOUSE_TO_PLAYER -> item.sellPrice();
                case PLAYER_TO_WAREHOUSE -> item.buyoutPrice();
                case PLAYER_TO_PLAYER -> BigDecimal.ZERO;
            };
            if (route != Route.PLAYER_TO_PLAYER) goods = goods.add(unit.multiply(BigDecimal.valueOf(line.quantity())));
            lines.add(new PricedLine(line.itemId(), line.quantity(), unit));
        }
        if (slots > 27) throw ApiProblem.conflict("parcel_too_large");
        var deliveryFee = route == Route.PLAYER_TO_PLAYER ? fee : BigDecimal.ZERO;
        boolean purchaseAtPickup = route == Route.PLAYER_TO_WAREHOUSE;
        var total = purchaseAtPickup ? BigDecimal.ZERO : goods.add(deliveryFee);
        if (!purchaseAtPickup) ApiProblem.money(total);
        else if (goods.signum() > 0) ApiProblem.money(goods);
        var site = route != Route.PLAYER_TO_PLAYER ? warehouses.select(normalized.items(), route == Route.PLAYER_TO_WAREHOUSE,
                route == Route.PLAYER_TO_WAREHOUSE ? normalized.pickup() : normalized.dropoff()) : null;
        var pickup = route == Route.WAREHOUSE_TO_PLAYER ? site.point() : normalized.pickup();
        var dropoff = route == Route.PLAYER_TO_WAREHOUSE ? site.point() : normalized.dropoff();
        if (pickup.equals(dropoff) || !pickup.world().equals(dropoff.world())) throw ApiProblem.invalid();
        var status = switch (route) {
            case WAREHOUSE_TO_PLAYER -> Status.AWAITING_PAYMENT;
            case PLAYER_TO_WAREHOUSE -> Status.QUEUED;
            case PLAYER_TO_PLAYER -> Status.OFFERED;
        };
        long id = rows.add(route, status, buyer, seller, points.save(pickup), points.save(dropoff), total);
        rows.start(id, actor, key, digest, goods, deliveryFee, clock.instant(), purchaseAtPickup);
        lines.forEach(line -> rows.line(id, line));
        if (site != null) warehouses.reserve(id, site.warehouseId(), route == Route.PLAYER_TO_WAREHOUSE);
        if (route == Route.WAREHOUSE_TO_PLAYER) payments.collect(id);
        users.notify(buyer, "ORDER", route == Route.PLAYER_TO_PLAYER ? "New offer for order " + id : "Order " + id + " created");
        operations.audit(actor, id, "ORDER_CREATED", "Created " + route + " order");
        return new Created(id, status, goods, deliveryFee, total);
    }

    private void validateEndpoint(WorldPoint point) {
        if (Math.abs((long) point.x()) >= 30_000_000 || Math.abs((long) point.z()) >= 30_000_000 || point.y() > 319
                || !point.world().matches("[A-Za-z0-9_:./-]+")) throw ApiProblem.invalid();
        if (!worlds.isEmpty() && !worlds.contains(point.world())) throw ApiProblem.conflict("delivery_world_unavailable");
    }

    private static Create canonical(Create input, long actor) {
        var lines = input.items();
        if (lines == null || lines.isEmpty() || lines.size() > 100) throw ApiProblem.invalid();
        var ids = new HashSet<Long>();
        for (var line : lines) {
            if (line == null || line.itemId() <= 0 || line.quantity() < 1 || line.quantity() > 1_000_000
                    || !ids.add(line.itemId())) throw ApiProblem.invalid();
        }
        switch (input.type()) {
            case WAREHOUSE_TO_PLAYER -> {
                if (!Points.storable(input.dropoff()) || input.pickup() != null || input.buyerId() != null || input.sellerPrice() != null)
                    throw ApiProblem.invalid();
            }
            case PLAYER_TO_WAREHOUSE -> {
                if (!Points.storable(input.pickup()) || input.dropoff() != null || input.buyerId() != null || input.sellerPrice() != null)
                    throw ApiProblem.invalid();
            }
            case PLAYER_TO_PLAYER -> {
                if (!Points.storable(input.pickup()) || !Points.storable(input.dropoff()) || input.pickup().equals(input.dropoff())
                        || input.buyerId() == null || input.buyerId() <= 0 || input.buyerId() == actor) throw ApiProblem.invalid();
                ApiProblem.money(input.sellerPrice());
            }
        }
        return new Create(input.type(), input.buyerId(), input.pickup(), input.dropoff(),
                lines.stream().sorted(Comparator.comparingLong(Line::itemId)).toList(),
                input.sellerPrice() == null ? null : input.sellerPrice().stripTrailingZeros());
    }

    private byte[] digest(Create request) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(request));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Cannot digest order request");
        }
    }
}
