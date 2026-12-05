package ru.astrosoup.mineberries.warehouse.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.messaging.common.AbstractTask;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.TaskState;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;
import ru.astrosoup.mineberries.messaging.common.domain.ItemAmount;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.messaging.supervisor.results.CourierParcelLoadResult;
import ru.astrosoup.mineberries.messaging.supervisor.results.CourierParcelUnloadResult;
import ru.astrosoup.mineberries.messaging.supervisor.tasks.LoadCourierParcel;
import ru.astrosoup.mineberries.messaging.supervisor.tasks.ReserveParcelPoint;
import ru.astrosoup.mineberries.messaging.supervisor.tasks.ReleaseParcelPoint;
import ru.astrosoup.mineberries.messaging.supervisor.tasks.RunInventory;
import ru.astrosoup.mineberries.messaging.supervisor.tasks.UnloadCourierParcel;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.payments.service.Payments;
import ru.astrosoup.mineberries.support.persistence.Points;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.service.Access;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.*;
import ru.astrosoup.mineberries.warehouse.persistence.CatalogStore;
import ru.astrosoup.mineberries.warehouse.persistence.WarehouseStore;
import tools.jackson.databind.ObjectMapper;

/** Owns stock reservations and all supervisor tasks, with database-backed results for delivery. */
@Service
@Transactional
public class Warehouses {
    private final WarehouseStore rows;
    private final CatalogStore catalog;
    private final Points points;
    private final Access access;
    private final Operations operations;
    private final Payments payments;
    private final TaskManager tasks;
    private final ObjectMapper json;
    private final Clock clock;

    Warehouses(WarehouseStore rows, CatalogStore catalog, Points points, Access access, Operations operations,
               Payments payments, TaskManager tasks, ObjectMapper json, Clock clock) {
        this.rows = rows;
        this.catalog = catalog;
        this.points = points;
        this.access = access;
        this.operations = operations;
        this.payments = payments;
        this.tasks = tasks;
        this.json = json;
        this.clock = clock;
    }

    @PostConstruct
    void attach() {
        tasks.reattach(RunInventory.class, this::inventoried);
        tasks.reattach(ReserveParcelPoint.class, this::allocated);
        tasks.reattach(ReleaseParcelPoint.class, this::cleared);
        tasks.reattach(LoadCourierParcel.class, this::loaded);
        tasks.reattach(UnloadCourierParcel.class, this::unloaded);
    }

    @Transactional(readOnly = true)
    public List<Site> list(SessionIdentity caller) {
        access.require(caller, "warehouse.view");
        return rows.sites();
    }

    @Transactional(readOnly = true)
    public List<Stock> stock(SessionIdentity caller, long id) {
        access.require(caller, "stock.view");
        site(id, false);
        return rows.stock(id);
    }

    public Site create(SessionIdentity caller, String name, WorldPoint point, int capacity) {
        long actor = access.require(caller, "warehouse.manage");
        if (!Points.storable(point) || capacity < 1) throw ApiProblem.invalid();
        long id = rows.addSite(ApiProblem.text(name, 100), points.save(point), capacity);
        operations.audit(actor, null, "WAREHOUSE_CREATED", "Warehouse " + id + " created");
        return site(id, false);
    }

    public void update(SessionIdentity caller, long id, String name, int capacity, boolean active) {
        long actor = access.require(caller, "warehouse.manage");
        var site = site(id, true);
        if (capacity < 1 || capacity < site.occupiedSlots()) throw ApiProblem.conflict("warehouse_capacity");
        rows.editSite(id, ApiProblem.text(name, 100), capacity, active);
        operations.audit(actor, null, "WAREHOUSE_EDITED", "Warehouse " + id + " changed");
    }

    public void adjust(SessionIdentity caller, long warehouse, long id, int quantity, String reason) {
        long actor = access.require(caller, "stock.edit");
        ApiProblem.text(reason, 500);
        var site = site(warehouse, true);
        var item = item(id);
        var previous = rows.stock(warehouse, id);
        if (quantity < 0 || previous != null && quantity < previous.reserved()) throw ApiProblem.conflict("stock_reserved");
        long projected = site.occupiedSlots() - slots(previous == null ? 0 : previous.quantity(), item.stackSize())
                + slots(quantity, item.stackSize());
        if (projected > site.capacity() && projected > site.occupiedSlots()) throw ApiProblem.conflict("warehouse_capacity");
        rows.setStock(warehouse, id, quantity);
        rows.changed(warehouse, 0);
        operations.audit(actor, null, "STOCK_ADJUSTED", "Warehouse " + warehouse + ", item " + id
                + " adjusted to " + quantity + ": " + reason);
    }

    /** A counted quarantine adjustment changes capacity only and cannot create saleable stock. */
    public void adjustQuarantine(SessionIdentity caller, long warehouse, Long slots, String reason) {
        long actor = access.require(caller, "stock.edit");
        ApiProblem.text(reason, 500);
        var site = site(warehouse, true);
        if (slots == null || slots < 0 || slots > Integer.MAX_VALUE) throw ApiProblem.invalid();
        if (slots == site.quarantineSlots()) return;
        rows.adjustQuarantine(warehouse, slots);
        operations.audit(actor, null, "WAREHOUSE_QUARANTINE_ADJUSTED", "Warehouse " + warehouse + " quarantine count " + slots + ": " + reason);
    }

    @Transactional(readOnly = true)
    public List<Inventory> inventories(SessionIdentity caller, long warehouse, int limit) {
        access.require(caller, "inventory.view");
        site(warehouse, false);
        return rows.inventories(warehouse, ApiProblem.limit(limit));
    }

    @Transactional(readOnly = true)
    public List<Discrepancy> inventoryDifferences(SessionIdentity caller, long warehouse, long check, int offset, int limit) {
        access.require(caller, "inventory.view");
        if (offset < 0 || offset > 100000) throw ApiProblem.invalid();
        if (!rows.ownsCheck(warehouse, check)) throw ApiProblem.missing();
        return rows.differences(check, offset, ApiProblem.limit(limit));
    }

    public long inventory(SessionIdentity caller, long warehouse) {
        long actor = access.require(caller, "inventory.run");
        long check = scan(warehouse);
        if (check == 0) throw ApiProblem.conflict("warehouse_stock_work_in_progress");
        operations.audit(actor, null, "INVENTORY_REQUESTED", "Warehouse " + warehouse + " inventory " + check);
        return check;
    }

    /** Starts a scan unless one is already running; both calls return the same check ID. */
    public long scan(long warehouse) {
        var site = site(warehouse, true);
        var running = rows.running(warehouse);
        if (running != null) return running.checkId();
        if (rows.stockInFlight(warehouse)) return 0;
        var expected = rows.stock(warehouse).stream().filter(stock -> stock.quantity() > 0)
                .map(stock -> new ItemAmount(stock.itemId(), stock.material(), stock.quantity())).toList();
        var task = new RunInventory(warehouse, expected);
        long id = rows.startInventory(warehouse, site.revision(), task.id());
        rows.due(warehouse, false);
        tasks.submit(task);
        return id;
    }

    @Transactional(readOnly = true)
    public List<Long> scanCandidates(boolean dirtyOnly) { return rows.activeIds(dirtyOnly); }

    /** Chooses one warehouse and holds its row lock until the caller persists the order and reservation. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Site select(List<Line> lines, boolean inbound) {
        return select(lines, inbound, null);
    }

    /** Prefer nearby warehouses in the caller's dimension without taking row locks in distance order. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Site select(List<Line> lines, boolean inbound, WorldPoint player) {
        int required = manifestSlots(lines);
        var sites = rows.activeIds(false).stream()
                .filter(id -> player == null || site(id, false).point().world().equals(player.world()))
                .map(id -> site(id, true)).filter(Site::active);
        Comparator<Site> near = Comparator.<Site>comparingDouble(site -> player == null ? 0
                : Math.hypot((double) site.point().x() - player.x(), (double) site.point().z() - player.z()))
                .thenComparingLong(Site::warehouseId);
        if (inbound) {
            return sites.filter(site -> site.occupiedSlots() + required <= site.capacity())
                    .min(Comparator.<Site>comparingDouble(s -> (double) s.occupiedSlots() / s.capacity()).thenComparing(near))
                    .orElseThrow(() -> ApiProblem.conflict("warehouse_capacity"));
        }
        return sites.filter(site -> available(site.warehouseId(), lines))
                .min(near).orElseThrow(() -> ApiProblem.conflict("insufficient_single_warehouse_stock"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(long order, long warehouse, boolean inbound) {
        var site = site(warehouse, true);
        if (rows.reservation(order) != null) return;
        var lines = catalog.lines(order);
        int required = manifestSlots(lines);
        if (!site.active()) throw ApiProblem.conflict("warehouse_inactive");
        if (inbound && site.occupiedSlots() + required > site.capacity()) throw ApiProblem.conflict("warehouse_capacity");
        if (!inbound && !available(warehouse, lines)) throw ApiProblem.conflict("insufficient_single_warehouse_stock");
        rows.hold(order, warehouse, inbound, required);
        if (!inbound) lines.forEach(line -> rows.reserveStock(warehouse, line.itemId(), line.quantity()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void release(long order) {
        var hold = rows.reservation(order);
        if (hold == null) return;
        site(hold.warehouseId(), true);
        hold = rows.reservation(order);
        if (!hold.state().equals("HELD")) return;
        if (!hold.inbound()) {
            long warehouse = hold.warehouseId();
            catalog.lines(order).forEach(line -> rows.reserveStock(warehouse, line.itemId(), -line.quantity()));
        }
        rows.reservationState(order, "RELEASED");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void allocateParcel(long order) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        if (rows.work(order, WorkKind.ALLOCATE) != null) return;
        var task = new ReserveParcelPoint(hold.warehouseId(), hold.slots(), true);
        submit(order, WorkKind.ALLOCATE, task);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void load(long order) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        if (hold.inbound() || rows.work(order, WorkKind.LOAD) != null) return;
        var items = catalog.lines(order).stream().map(l -> new ItemAmount(l.itemId(), item(l.itemId()).material(), l.quantity())).toList();
        submit(order, WorkKind.LOAD, new LoadCourierParcel(hold.warehouseId(), requireParcel(order), items,
                rows.work(order, WorkKind.ALLOCATE).taskId()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void unload(long order, boolean intake) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        var kind = intake ? WorkKind.INTAKE : WorkKind.RESTOCK;
        if (hold.inbound() != intake || rows.work(order, kind) != null) return;
        var items = intake ? catalog.lines(order).stream()
                .map(l -> new ItemAmount(l.itemId(), item(l.itemId()).material(), l.quantity())).toList()
                : json.readValue(rows.work(order, WorkKind.LOAD).report(), CourierParcelLoadResult.class).loadedItems();
        submit(order, kind, new UnloadCourierParcel(hold.warehouseId(), requireParcel(order),
                rows.work(order, WorkKind.ALLOCATE).taskId(), items));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void clearParcel(long order) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        releaseParcel(order);
    }

    /** Request an empty check after staff have physically cleared a completed intake's leftovers. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void verifyClearedIntake(long order, long actor) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        if (rows.work(order, WorkKind.RELEASE) != null) return;
        var intake = rows.work(order, WorkKind.INTAKE);
        if (!hold.inbound() || intake == null || !intake.confirmed()
                || json.readValue(intake.report(), CourierParcelUnloadResult.class).remainingItems().isEmpty()
                || rows.parcel(order) == null) throw ApiProblem.conflict("no_intake_remainder");
        releaseParcel(order);
        operations.audit(actor, order, "PARCEL_RELEASE_REQUESTED", "Requested verification of cleared intake remainder");
    }

    /** No courier may return this order to the warehouse once this space is released. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseReturnSpace(long order) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        rows.returnSpace(order, 0);
    }

    /** The stock was debited when loaded. Record the loss without removing stock a second time. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordOutboundLoss(long order) {
        var hold = requireHold(order);
        site(hold.warehouseId(), true);
        catalog.lines(order).forEach(line -> rows.shortfall(order, line.itemId(), line.quantity()));
        rows.returnSpace(order, 0);
        rows.changed(hold.warehouseId(), 0);
    }

    @Transactional(readOnly = true)
    public Reservation reservation(long order) { return rows.reservation(order); }

    @Transactional(readOnly = true)
    public Work work(long order, WorkKind kind) { return rows.work(order, kind); }

    @Transactional(readOnly = true)
    public List<Work> works(long order) { return rows.works(order); }

    @Transactional(readOnly = true)
    public WorldPoint parcel(long order) { return rows.parcel(order); }

    private void allocated(ReserveParcelPoint task) {
        var work = pending(task);
        if (work == null) return;
        if (task.state() == TaskState.COMPLETED) {
            var result = task.result().join();
            var site = site(task.getWarehouseId(), true);
            if (result.warehouseId() == site.warehouseId() && Points.storable(result.parcelPoint())
                    && result.parcelPoint().world().equals(site.point().world())
                    && rows.lease(work.orderId(), points.save(result.parcelPoint()))) {
                rows.finish(task.id(), "CONFIRMED", json.writeValueAsString(result));
                return;
            }
        }
        review(work, "Supervisor did not verify an exclusive parcel point", null);
    }

    private void releaseParcel(long order) {
        if (rows.parcel(order) != null && rows.work(order, WorkKind.RELEASE) == null) {
            submit(order, WorkKind.RELEASE, new ReleaseParcelPoint(rows.work(order, WorkKind.ALLOCATE).taskId()));
        }
    }

    private void cleared(ReleaseParcelPoint task) {
        var work = pending(task);
        if (work == null) return;
        if (task.state() == TaskState.COMPLETED && task.getAllocationId().equals(task.result().join().allocationId())) {
            rows.clear(work.orderId(), clock.instant());
            rows.finish(task.id(), "CONFIRMED", null);
        } else {
            review(work, "Supervisor did not verify empty parcel release", null);
        }
    }

    private void loaded(LoadCourierParcel task) {
        var work = pending(task);
        if (work == null) return;
        if (task.state() != TaskState.COMPLETED) {
            review(work, "Parcel load not confirmed", null);
            return;
        }
        var result = task.result().join();
        String report = json.writeValueAsString(result);
        var expected = quantities(task.getItems());
        var loaded = quantities(result.loadedItems());
        var accounted = new HashMap<>(loaded);
        quantities(result.missingItems()).forEach((key, qty) -> accounted.merge(key, qty, Warehouses::boundedAdd));
        site(task.getWarehouseId(), true);
        if (!task.getParcelPoint().equals(result.parcelPoint()) || !accounted.equals(expected)) {
            task.getItems().forEach(item -> rows.holdStock(task.getWarehouseId(), item.itemId()));
            review(work, "Parcel load did not match expected stock or container", report);
            return;
        }
        int returnSlots = 0;
        for (var line : task.getItems()) {
            int amount = loaded.getOrDefault(new Material(line), 0);
            rows.debitAndRelease(task.getWarehouseId(), line.itemId(), amount, line.quantity());
            returnSlots += slots(amount, item(line.itemId()).stackSize());
            if (amount < line.quantity()) rows.holdStock(task.getWarehouseId(), line.itemId());
        }
        rows.returnSpace(work.orderId(), returnSlots);
        rows.reservationState(work.orderId(), "CONSUMED");
        rows.changed(task.getWarehouseId(), 0);
        if (!expected.equals(loaded)) review(work, "Part of outbound order was not loaded", report);
        else rows.finish(task.id(), "CONFIRMED", report);
    }

    private void unloaded(UnloadCourierParcel task) {
        var work = pending(task);
        if (work == null) return;
        if (task.state() != TaskState.COMPLETED) {
            review(work, "Parcel unload not confirmed", null);
            return;
        }
        var result = task.result().join();
        String report = json.writeValueAsString(result);
        if (!task.getParcelPoint().equals(result.parcelPoint())) {
            review(work, "Supervisor unloaded a different parcel", report);
            return;
        }
        boolean intake = work.kind() == WorkKind.INTAKE;
        boolean legacyPurchase = intake && !rows.purchaseAtPickup(work.orderId());
        if (legacyPurchase) payments.lockIntakePayee(work.orderId());
        site(task.getWarehouseId(), true);
        var actual = quantities(result.unloadedItems());
        if (task.getAllocationId() != null && result.storage() == null) {
            review(work, "Unload did not distinguish stocked and quarantined goods", report);
            return;
        }
        var stocked = result.storage() == null ? actual : quantities(result.storage().stockedItems());
        var quarantined = result.storage() == null ? null : quantities(result.storage().quarantinedItems());
        if (quarantined != null) {
            var accounted = new HashMap<>(stocked);
            quarantined.forEach((key, qty) -> accounted.merge(key, qty, Warehouses::boundedAdd));
            if (!accounted.equals(actual)) {
                review(work, "Storage evidence does not account for the unloaded parcel", report);
                return;
            }
        }
        var expected = new HashMap<Material, Integer>();
        BigDecimal owed = BigDecimal.ZERO;
        if (intake) {
            for (var line : catalog.intakePrices(work.orderId())) {
                var key = new Material(line.itemId(), Catalog.material(line.material()));
                expected.put(key, line.quantity());
                int accepted = Math.min(line.quantity(), stocked.getOrDefault(key, 0));
                rows.intakeLine(work.orderId(), line.itemId(), accepted, line.price());
                if (accepted > 0) rows.addStock(task.getWarehouseId(), line.itemId(), accepted);
                owed = owed.add(line.price().multiply(BigDecimal.valueOf(accepted)));
            }
        } else {
            var load = rows.work(work.orderId(), WorkKind.LOAD);
            var moved = json.readValue(load.report(), CourierParcelLoadResult.class);
            expected.putAll(quantities(moved.loadedItems()));
            expected.forEach((key, quantity) -> {
                int accepted = Math.min(quantity, stocked.getOrDefault(key, 0));
                if (accepted > 0) rows.addStock(task.getWarehouseId(), key.itemId(), accepted);
            });
            if (stocked.equals(expected) && actual.equals(expected) && result.remainingItems().isEmpty()) rows.returnSpace(work.orderId(), 0);
        }
        int quarantine = surplusSlots(quarantined == null ? actual : quarantined, quarantined == null ? expected : Map.of());
        rows.changed(task.getWarehouseId(), quarantine);
        rows.reservationState(work.orderId(), "CONSUMED");
        if (result.remainingItems().isEmpty()) releaseParcel(work.orderId());
        boolean discrepancy = !stocked.equals(expected) || !actual.equals(expected) || !result.remainingItems().isEmpty();
        if (discrepancy) {
            operations.report(work.orderId(), "DISCREPANCY", "HIGH", "Verified unload differed from the manifest, task " + task.id());
        }
        if (legacyPurchase && owed.signum() > 0) {
            try {
                DomainPreconditions.amount(owed, "verified purchase");
            } catch (IllegalArgumentException overflow) {
                review(work, "Intake total cannot be represented by the economy contract", report);
                return;
            }
            payments.intake(work.orderId(), owed);
        }
        rows.finish(task.id(), !intake && discrepancy ? "REVIEW" : "CONFIRMED", report);
    }

    private int surplusSlots(Map<Material, Integer> actual, Map<Material, Integer> expected) {
        int quarantine = 0;
        for (var entry : actual.entrySet()) {
            int extra = entry.getValue() - expected.getOrDefault(entry.getKey(), 0);
            if (extra <= 0) continue;
            var id = entry.getKey().itemId();
            var item = id == null ? null : catalog.find(id, false, false);
            quarantine = boundedAdd(quarantine, slots(extra, item == null ? 1 : item.stackSize()));
        }
        return quarantine;
    }

    private void inventoried(RunInventory task) {
        if (!task.state().isTerminal()) return;
        var check = rows.lockInventory(task.id());
        if (check == null || !check.status().equals("RUNNING")) return;
        var site = site(task.getWarehouseId(), true);
        if (task.state() != TaskState.COMPLETED || task.result().join().warehouseId() != site.warehouseId()) {
            rows.finishInventory(check.checkId(), true, false, null);
            operations.report(null, "DISCREPANCY", "MEDIUM", "Inventory not verified, check " + check.checkId());
            return;
        }
        var result = task.result().join();
        boolean stale = site.revision() != check.revision() || rows.stockInFlight(site.warehouseId());
        rows.finishInventory(check.checkId(), false, stale, json.writeValueAsString(result));
        if (stale) rows.due(site.warehouseId(), true);
        var expected = quantities(task.getExpectedItems());
        var actual = quantities(result.actualItems());
        var keys = new HashSet<>(expected.keySet());
        keys.addAll(actual.keySet());
        for (var key : keys) {
            int before = expected.getOrDefault(key, 0);
            int found = actual.getOrDefault(key, 0);
            if (before == found) continue;
            // Only recognize a known identity when both the catalog ID and the material agree.
            var item = key.itemId() == null ? null : catalog.find(key.itemId(), false, false);
            Long id = item != null && Catalog.material(item.material()).equals(key.key()) ? item.itemId() : null;
            if (id == null) continue; // Record untrusted material identities below, without inventing a catalog entry.
            rows.discrepancy(check.checkId(), id, key.key(), before, found);
            if (!stale && found < before) rows.holdStock(site.warehouseId(), id);
        }
        var unknown = new HashMap<String, Integer>();
        actual.forEach((key, qty) -> {
            var item = key.itemId() == null ? null : catalog.find(key.itemId(), false, false);
            if (item == null || !Catalog.material(item.material()).equals(key.key())) {
                unknown.merge(key.key().substring(0, Math.min(100, key.key().length())), qty, Warehouses::boundedAdd);
            }
        });
        unknown.forEach((material, qty) -> rows.discrepancy(check.checkId(), null, material, 0, qty));
        if (!actual.equals(expected)) {
            operations.report(null, "DISCREPANCY", "HIGH", "Warehouse inventory discrepancies, check " + check.checkId());
        }
    }

    private Work pending(AbstractTask<?> task) {
        if (!task.state().isTerminal()) return null;
        var work = rows.lockWork(task.id());
        return work == null || !work.state().equals("SUBMITTED") ? null : work;
    }

    private void review(Work work, String details, String report) {
        rows.finish(work.taskId(), "REVIEW", report);
        operations.report(work.orderId(), "DISCREPANCY", "HIGH", details + ", task " + work.taskId());
    }

    private void submit(long order, WorkKind kind, AbstractTask<?> task) {
        rows.submit(order, kind, task.id());
        tasks.submit(task);
    }

    private Reservation requireHold(long order) {
        var hold = rows.reservation(order);
        if (hold == null) throw ApiProblem.conflict("stock_not_reserved");
        return hold;
    }

    private WorldPoint requireParcel(long order) {
        var point = rows.parcel(order);
        if (point == null) throw ApiProblem.conflict("parcel_not_reserved");
        return point;
    }

    private Site site(long id, boolean lock) {
        var site = rows.site(id, lock);
        if (site == null) throw ApiProblem.missing();
        return site;
    }

    private Item item(long id) {
        var item = catalog.find(id, false, false);
        if (item == null) throw ApiProblem.missing();
        return item;
    }

    private boolean available(long site, List<Line> lines) {
        return lines.stream().allMatch(line -> {
            var stock = rows.stock(site, line.itemId());
            return stock != null && stock.available() >= line.quantity();
        });
    }

    private int manifestSlots(List<Line> lines) {
        if (lines == null || lines.isEmpty() || lines.size() > 100) throw ApiProblem.invalid();
        var ids = new HashSet<Long>();
        int total = 0;
        for (var line : lines) {
            if (line.quantity() < 1 || line.quantity() > 1000000 || !ids.add(line.itemId())) throw ApiProblem.invalid();
            total += slots(line.quantity(), item(line.itemId()).stackSize());
        }
        return total;
    }

    private static int slots(int quantity, int stack) { return (int) ((quantity + (long) stack - 1) / stack); }

    private static int boundedAdd(int one, int two) { return (int) Math.min(Integer.MAX_VALUE, (long) one + two); }

    private static Map<Material, Integer> quantities(List<ItemAmount> items) {
        var result = new HashMap<Material, Integer>();
        items.forEach(item -> result.merge(new Material(item), item.quantity(), Warehouses::boundedAdd));
        return result;
    }

    /** Catalog ID and normalized Minecraft material jointly identify an eligible received item. */
    private record Material(Long itemId, String key) {
        Material(ItemAmount item) { this(item.itemId(), Catalog.material(item.material())); }
    }
}
