import { inBounds, type WarehouseConfig } from "./config.js";
import { Catalog, digest, equalCounts, fits, roomFor, slotsRequired, subtract, type Count, type Inventory } from "./items.js";
import { Job } from "./job.js";
import type { Locker } from "./store.js";
import { Busy, Cancelled, now, Refusal } from "./util.js";
import { type ChestRef, type Role, World } from "./world.js";
import { normalizedMaterial, samePoint, type ItemAmount, type Point, type Task } from "./wire.js";

type WarehouseTask = Task<"supervisor.run_inventory" | "supervisor.reserve_parcel_point" |
  "supervisor.release_parcel_point" | "supervisor.load_courier_parcel" | "supervisor.unload_courier_parcel">;
type LockerUpdate = { id: string; phase: "loaded" | "unloaded"; manifest: ItemAmount[] };
type VerifiedWarehouseReport = { warehouseReport: object; locker: LockerUpdate };
type Fixture = { ref: ChestRef; role: "PARCEL" | "STOCK" | "QUARANTINE" };
type Batch = { source: Fixture; destination: Fixture; cargo: Count[] };
type InventoryProof = { chest: Count[]; player: Count[] };
interface Transfer {
  locker: string;
  kind: "loading" | "unloading";
  batches: Batch[];
  index: number;
  step: "take" | "put";
  original: Count[];
  manifest: ItemAmount[];
}

function occupy(inventory: Inventory, item: Count, count: number): void {
  for (const stack of inventory.stacks) {
    if (stack.key !== item.key) continue;
    const step = Math.min(count, item.max - stack.count);
    stack.count += step;
    count -= step;
  }
  while (count > 0) {
    const step = Math.min(count, item.max);
    inventory.stacks.push({ ...item, count: step, slot: -1, silkUses: 0 });
    count -= step;
  }
}

export function discrepancies(expected: readonly ItemAmount[], actual: readonly ItemAmount[]) {
  const totals = new Map<string, { itemId: number | null; material: string; expectedQuantity: number; actualQuantity: number }>();
  for (const [side, rows] of [["expectedQuantity", expected], ["actualQuantity", actual]] as const) {
    for (const line of rows) {
      const material = normalizedMaterial(line.material);
      const key = `${line.itemId}:${material}`;
      const total = totals.get(key) ?? { itemId: line.itemId, material, expectedQuantity: 0, actualQuantity: 0 };
      total[side] += line.quantity;
      totals.set(key, total);
    }
  }
  return [...totals.values()].filter(i => i.actualQuantity !== i.expectedQuantity);
}

export class Warehouses {
  constructor(readonly sites: readonly WarehouseConfig[]) {}

  byId(id: number): WarehouseConfig {
    const site = this.sites.find(w => w.warehouseId === id);
    if (!site) throw new Refusal("Warehouse is not configured in Service B");
    return site;
  }

  at(point: Point): WarehouseConfig | undefined {
    return this.sites.find(site => inBounds(point, site.bounds));
  }
}

export class Supervisor {
  constructor(readonly world: World, private readonly sites: Warehouses, private readonly catalog: Catalog) {}

  async run(task: WarehouseTask, job: Job): Promise<void> {
    const report = job.previous as (VerifiedWarehouseReport & { transfer?: Transfer }) | null;
    if (report?.warehouseReport && report.locker) {
      await job.complete(report.warehouseReport, { locker: report.locker });
      return;
    }
    if (task.type === "supervisor.reserve_parcel_point") {
      const prior = await job.store.leaseById(job.id);
      if (prior) {
        await job.complete({ warehouseId: prior.warehouseId, parcelPoint: prior.point });
        return;
      }
    }
    if (task.type === "supervisor.release_parcel_point") {
      const lease = await job.store.leaseById(task.payload.allocationId.toLowerCase());
      if (lease?.phase === "released") {
        await job.complete({ allocationId: lease.id });
        return;
      }
    }
    if (!report?.transfer && await job.store.acted(job.id)) {
      await job.fail("Interrupted warehouse work needs physical reconciliation; no move was repeated", true);
      return;
    }
    if (!report?.transfer) await job.check();
    await job.accepted(this.world.session.nickname);
    if (task.type === "supervisor.release_parcel_point") {
      const lease = await job.store.leaseById(task.payload.allocationId.toLowerCase());
      if (!lease) throw new Refusal("Unknown parcel allocation");
      if (lease.phase !== "released") {
        const site = this.sites.byId(lease.warehouseId);
        const ref = await this.world.locker(lease.point);
        const fresh = await this.world.read(ref, this.lockerGuard(site, ref));
        if (fresh.chest.stacks.length) throw new Refusal("Parcel is not empty; its allocation was kept");
        await job.check();
        if (!await job.store.release(lease.id)) throw new Refusal("Parcel has unresolved work or custody");
      }
      await job.complete({ allocationId: lease.id });
      return;
    }
    const site = this.sites.byId(task.payload.warehouseId);
    if (task.type === "supervisor.reserve_parcel_point") {
      if (task.payload.minimumSlots > 27) throw new Refusal("Parcel exceeds one Ender Chest load");
      const { lockers } = await this.world.discover(site, true);
      let busy = false;
      for (const ref of lockers) {
        await job.check();
        const occupied = await job.store.leaseAt(ref.point);
        if (occupied) {
          busy ||= occupied.reusable && occupied.phase !== "released";
          continue;
        }
        let empty = false;
        try { empty = (await this.world.read(ref, this.lockerGuard(site, ref))).chest.stacks.length === 0; }
        catch (error) {
          if (!(error instanceof Refusal)) throw error;
        }
        if (!empty) continue;
        await job.check();
        if (await job.store.reserve(job.id, site.warehouseId, ref.point, task.schemaVersion === 2)) {
          await job.complete({ warehouseId: site.warehouseId, parcelPoint: ref.point });
          return;
        }
      }
      if (busy) throw new Busy();
      throw new Refusal("No accessible, verified empty parcel locker is available");
    }
    if (task.type === "supervisor.run_inventory") {
      const { chests } = await this.world.discover(site, true);
      const items: Count[] = [];
      for (const { chest, role } of chests) {
        if (role !== "STOCK") continue;
        await job.check();
        const view = await this.world.read(chest, this.guard(site, chest, "STOCK"));
        items.push(...view.chest.stacks);
      }
      await job.check();
      const actualItems = this.catalog.withManifest(task.payload.expectedItems).amounts(items);
      await job.complete({ warehouseId: site.warehouseId, actualItems,
        discrepancies: discrepancies(task.payload.expectedItems, actualItems), completedAt: now() });
      return;
    }
    if (task.schemaVersion === 2 && await job.store.supervisorOccupied(job.id)) throw new Busy();
    if (!report?.transfer && await job.store.supervisorFenced() && this.world.inventory().stacks.length) {
      throw new Refusal("The supervisor still holds items from unreconciled work");
    }
    const generation = task.schemaVersion === 2 ? task.payload.allocationId?.toLowerCase() : undefined;
    const lease = generation ? await job.store.leaseById(generation) : await job.store.leaseAt(task.payload.parcelPoint);
    if (!lease || lease.phase === "released" || (!generation && lease.reusable) || lease.warehouseId !== site.warehouseId ||
        !samePoint(lease.point, task.payload.parcelPoint) || !inBounds(lease.point, site.lockers)) {
      throw new Refusal("Parcel has no matching warehouse allocation");
    }
    if (generation && (task.type === "supervisor.load_courier_parcel" || task.payload.declaredItems)) {
      const transfer = report?.transfer ?? await this.plan(job, site, lease, task.type === "supervisor.load_courier_parcel"
        ? { kind: "loading", items: task.payload.items } : { kind: "unloading", items: task.payload.declaredItems! });
      await this.advance(job, site, lease, transfer);
      return;
    }
    if (task.type === "supervisor.load_courier_parcel") await this.load(job, site, lease, task.payload.items);
    else await this.unload(job, site, lease, task.schemaVersion === 2 ? task.payload.declaredItems : undefined);
  }

  private guard(site: WarehouseConfig, ref: ChestRef, role: Role): () => void {
    return () => {
      if (this.world.stockRole(site, ref) !== role) throw new Refusal("Warehouse label changed or is ambiguous");
    };
  }

  private lockerGuard(site: WarehouseConfig, ref: ChestRef): () => void {
    return () => {
      if (!this.world.isLocker(site, ref)) throw new Refusal("Parcel chest does not belong to the unlabelled locker area");
    };
  }

  private guardFixture(site: WarehouseConfig, fixture: Fixture) {
    return fixture.role === "PARCEL" ? this.lockerGuard(site, fixture.ref) : this.guard(site, fixture.ref, fixture.role);
  }

  /** Plan against fresh windows, reserving any shared storage before taking custody. */
  private async plan(job: Job, site: WarehouseConfig, lease: Locker,
    input: { kind: Transfer["kind"]; items: ItemAmount[] }): Promise<Transfer> {
    const scoped = this.catalog.withManifest(input.items);
    const expected = scoped.manifest(input.items);
    const { chests } = await this.world.discover(site, true);
    const parcel: Fixture = { ref: await this.world.locker(lease.point), role: "PARCEL" };
    const handoffs = chests.filter(c => c.role === "STOCK" || input.kind === "unloading" && c.role === "QUARANTINE");
    await job.store.holdHandoffs(job.id, handoffs.map(c => c.chest.point));
    const initial = await this.world.read(parcel.ref, this.guardFixture(site, parcel));
    const original = digest(initial.chest.stacks);
    const batches: Batch[] = [];
    if (input.kind === "loading") {
      if (original.length) throw new Refusal("Outbound parcel locker is not empty");
      const needed = new Map([...expected].map(([material, line]) => [material, line.quantity]));
      for (const { chest } of handoffs) {
        if (![...needed.values()].some(n => n > 0)) break;
        await job.check();
        const source: Fixture = { ref: chest, role: "STOCK" };
        const stock = await this.world.read(chest, this.guardFixture(site, source));
        const cargo = digest(stock.chest.stacks).flatMap(item => {
          const count = item.plain ? Math.min(item.count, needed.get(item.material) ?? 0) : 0;
          if (!count) return [];
          needed.set(item.material, needed.get(item.material)! - count);
          return [{ ...item, count }];
        });
        if (!fits(initial.player, cargo)) throw new Refusal("Outbound batch exceeds available player inventory");
        if (cargo.length) batches.push({ source, destination: parcel, cargo });
      }
      if (!fits(initial.chest, batches.flatMap(b => b.cargo))) throw new Refusal("Outbound parcel exceeds locker capacity");
    } else {
      const destinations: { fixture: Fixture; inventory: Inventory }[] = [];
      for (const { chest, role } of handoffs) {
        if (role === "RESUPPLY") continue;
        await job.check();
        const fixture: Fixture = { ref: chest, role };
        const view = await this.world.read(chest, this.guardFixture(site, fixture));
        destinations.push({ fixture, inventory: view.chest });
      }
      const distribute = (item: Count, quantity: number, role: Fixture["role"]) => {
        let remaining = quantity;
        for (const { fixture, inventory } of destinations) {
          if (fixture.role !== role) continue;
          const count = Math.min(remaining, roomFor(inventory, item), roomFor(initial.player, item));
          if (count <= 0) continue;
          batches.push({ source: parcel, destination: fixture, cargo: [{ ...item, count }] });
          occupy(inventory, item, count);
          remaining -= count;
        }
        return quantity - remaining;
      };
      for (const item of original) {
        const stocked = distribute(item, item.plain ? Math.min(item.count, expected.get(item.material)?.quantity ?? 0) : 0, "STOCK");
        distribute(item, item.count - stocked, "QUARANTINE");
      }
    }
    await job.check();
    const transfer: Transfer = { locker: lease.id, kind: input.kind, manifest: input.items, original, batches, index: 0, step: "take" };
    await job.save({ transfer });
    return transfer;
  }

  private async advance(job: Job, site: WarehouseConfig, lease: Locker, transfer: Transfer): Promise<void> {
    if (lease.id !== transfer.locker || !await job.store.beginLocker(lease.id, job.id, transfer.kind)) {
      throw new Refusal("Warehouse parcel generation changed during recovery");
    }
    try {
      while (transfer.index < transfer.batches.length) {
        const batch = transfer.batches[transfer.index]!;
        const take = transfer.step === "take";
        const fixture = take ? batch.source : batch.destination;
        const guard = this.guardFixture(site, fixture);
        const actionKind = `warehouse:${transfer.index}:${transfer.step}`;
        const next: Transfer = take ? { ...transfer, step: "put" } : { ...transfer, index: transfer.index + 1, step: "take" };
        const commit = async (id: string, proof: InventoryProof) => {
          await job.store.observe(id, proof, { taskId: job.id, checkpoint: { transfer: next } });
          Object.assign(transfer, next);
        };
        const prior = await job.store.actionIntent<InventoryProof>(job.id, actionKind);
        if (prior) {
          const view = await this.world.read(fixture.ref, guard);
          const before = prior.detail;
          const after = take ? { chest: subtract(before.chest, batch.cargo), player: [...before.player, ...batch.cargo] }
            : { chest: [...before.chest, ...batch.cargo], player: subtract(before.player, batch.cargo) };
          if (equalCounts(view.chest.stacks, after.chest) && equalCounts(view.player.stacks, after.player)) {
            await commit(prior.id, { chest: digest(after.chest), player: digest(after.player) });
            continue;
          }
          if (!equalCounts(view.chest.stacks, before.chest) || !equalCounts(view.player.stacks, before.player)) {
            throw new Refusal("Interrupted warehouse batch has no unambiguous custody proof");
          }
        }
        if (take && await job.cancelled()) {
          if (!transfer.index && !prior) await job.check();
          break;
        }
        if (job.signal.aborted) await job.check();
        await this.world.move(fixture.ref, transfer.step, batch.cargo, {
          guard,
          before: snapshot => job.before(actionKind, { chest: digest(snapshot.chest.stacks), player: digest(snapshot.player.stacks) }, !take),
          verified: (id, snapshot) => commit(id, { chest: digest(snapshot.chest.stacks), player: digest(snapshot.player.stacks) }),
        });
      }
      const parcel = await this.world.locker(lease.point);
      const view = await this.world.read(parcel, this.lockerGuard(site, parcel));
      const finished = transfer.batches.slice(0, transfer.index);
      const moved = finished.flatMap(batch => batch.cargo);
      const catalog = this.catalog.withManifest(transfer.manifest);
      const actual = catalog.amounts(moved);
      if (transfer.kind === "loading") {
        if (!equalCounts(view.chest.stacks, moved)) throw new Refusal("Outbound parcel changed before confirmation");
        const byMaterial = new Map(actual.map(line => [line.material, line.quantity]));
        const manifest = [...catalog.manifest(transfer.manifest).entries()];
        const loadedItems = manifest.flatMap(([key, line]) => byMaterial.has(key) ? [{ ...line, quantity: byMaterial.get(key)! }] : []);
        const missingItems = manifest.flatMap(([key, line]) => {
          const missing = line.quantity - (byMaterial.get(key) ?? 0);
          return missing > 0 ? [{ ...line, quantity: missing }] : [];
        });
        await this.finishMovement(job, { parcelPoint: lease.point, loadedItems, missingItems, loadedAt: now() },
          { id: lease.id, phase: "loaded", manifest: loadedItems });
      } else {
        if (!equalCounts(view.chest.stacks, subtract(transfer.original, moved))) throw new Refusal("Inbound parcel changed before confirmation");
        const storage = Object.fromEntries((["STOCK", "QUARANTINE"] as const).map(role =>
          [role === "STOCK" ? "stockedItems" : "quarantinedItems",
            catalog.amounts(finished.filter(batch => batch.destination.role === role).flatMap(batch => batch.cargo))]));
        await this.finishMovement(job, { parcelPoint: lease.point, unloadedItems: actual,
          remainingItems: catalog.amounts(view.chest.stacks), storage, unloadedAt: now() },
        { id: lease.id, phase: "unloaded", manifest: transfer.manifest });
      }
    } catch (error) {
      // With no intent, the operation can release its provisional locker state. With
      // an intent, leave it attached to this generation and recover on this account.
      await job.store.abortLocker(lease.id, job.id, transfer.kind === "loading" || lease.transportSide === "dropoff" ? "reserved" : "loaded");
      throw error;
    }
  }

  private async load(job: Job, site: WarehouseConfig, lease: Locker, items: ItemAmount[]): Promise<void> {
    const scoped = this.catalog.withManifest(items);
    const manifest = scoped.manifest(items);
    const { chests } = await this.world.discover(site, true);
    const parcel = await this.world.locker(lease.point);
    const view = await this.world.read(parcel, this.lockerGuard(site, parcel));
    if (view.chest.stacks.length) throw new Refusal("Outbound parcel locker is not empty");

    const needed = new Map([...manifest].map(([name, line]) => [name, line.quantity]));
    const moves: { chest: ChestRef; amounts: Count[] }[] = [];
    for (const { chest, role } of chests) {
      if (role !== "STOCK" || ![...needed.values()].some(n => n > 0)) continue;
      await job.check();
      const stock = await this.world.read(chest, this.guard(site, chest, "STOCK"));
      const take = digest(stock.chest.stacks).flatMap(item => {
        const count = item.plain ? Math.min(item.count, needed.get(item.material) ?? 0) : 0;
        if (!count) return [];
        needed.set(item.material, needed.get(item.material)! - count);
        return [{ ...item, count }];
      });
      if (take.length) moves.push({ chest, amounts: take });
    }
    if (slotsRequired(moves.flatMap(m => m.amounts)) > 27 || moves.some(m => !fits(view.player, m.amounts))) {
      throw new Refusal("Outbound parcel would exceed available inventory capacity");
    }
    if (job.task.schemaVersion === 2) await job.store.holdHandoffs(job.id, moves.map(m => m.chest.point));
    await job.check();
    if (!await job.store.beginLocker(lease.id, job.id, "loading")) throw new Refusal("Parcel is not available for loading");
    const loaded: Count[] = [];
    try {
      for (const move of moves) {
        // After a verified withdrawal finish that batch even if cancel races the deposit.
        if (loaded.length && await job.cancelled()) break;
        await this.world.move(move.chest, "take", move.amounts,
          job.move("stock_take", move.chest.point, false, this.guard(site, move.chest, "STOCK")));
        await this.world.move(parcel, "put", move.amounts,
          job.move("parcel_load", parcel.point, true, this.lockerGuard(site, parcel)));
        loaded.push(...move.amounts);
      }
      if (!loaded.length) await job.check();
      const actual = (await this.world.read(parcel, this.lockerGuard(site, parcel))).chest.stacks;
      if (!equalCounts(actual, loaded)) throw new Refusal("Parcel load readback does not match the verified batches");
      const counts = new Map(scoped.amounts(loaded).map(i => [i.material, i.quantity]));
      const loadedItems: ItemAmount[] = [], missingItems: ItemAmount[] = [];
      for (const [material, line] of manifest) {
        const quantity = counts.get(material) ?? 0;
        if (quantity) loadedItems.push({ ...line, quantity });
        if (quantity < line.quantity) missingItems.push({ ...line, quantity: line.quantity - quantity });
      }
      await this.finishMovement(job, { parcelPoint: lease.point, loadedItems, missingItems, loadedAt: now() },
        { id: lease.id, phase: "loaded", manifest: loadedItems });
    } catch (error) {
      await job.store.abortLocker(lease.id, job.id, "reserved");
      throw error;
    }
  }

  private async unload(job: Job, site: WarehouseConfig, lease: Locker, declared?: ItemAmount[]): Promise<void> {
    const manifest = declared ?? lease.manifest;
    if (!manifest) throw new Refusal("Unload lacks a declaration tied to the parcel");
    const scoped = this.catalog.withManifest(manifest);
    const expected = scoped.manifest(manifest);
    const { chests } = await this.world.discover(site, true);
    const parcel = await this.world.locker(lease.point);
    const original = digest((await this.world.read(parcel, this.lockerGuard(site, parcel))).chest.stacks);
    if (declared) await job.store.holdHandoffs(job.id, chests.filter(c => c.role !== "RESUPPLY").map(c => c.chest.point));
    await job.check();
    if (!await job.store.beginLocker(lease.id, job.id, "unloading")) throw new Refusal("Parcel is not available for unloading");

    const unloaded: Count[] = [], stockedItems: Count[] = [], quarantinedItems: Count[] = [];
    try {
      const distribute = async (item: Count, count: number, role: "STOCK" | "QUARANTINE"): Promise<number> => {
        let remaining = count;
        for (const { chest, role: found } of chests) {
          if (found !== role || remaining <= 0) continue;
          if (unloaded.length && await job.cancelled()) break;
          await job.check();
          const view = await this.world.read(chest, this.guard(site, chest, role));
          const count = Math.min(remaining, roomFor(view.chest, item), roomFor(view.player, item));
          if (count < 1) continue;
          const batch = [{ ...item, count }];
          await this.world.move(parcel, "take", batch,
            job.move("parcel_unload", parcel.point, false, this.lockerGuard(site, parcel)));
          await this.world.move(chest, "put", batch, job.move("storage_put", chest.point, true, this.guard(site, chest, role)));
          unloaded.push(...batch);
          (role === "STOCK" ? stockedItems : quarantinedItems).push(...batch);
          remaining -= count;
        }
        return count - remaining;
      };
      for (const item of original) {
        if (unloaded.length && await job.cancelled()) break;
        const eligible = item.plain ? Math.min(item.count, expected.get(item.material)?.quantity ?? 0) : 0;
        const stocked = await distribute(item, eligible, "STOCK");
        // v1 has one unloadedItems list. Do not quarantine any same-identity items
        // while doing so would make A credit quantities that never reached STOCK.
        if (declared || stocked === eligible) await distribute(item, item.count - (declared ? stocked : eligible), "QUARANTINE");
      }
      if (!unloaded.length) await job.check();
      const remaining = (await this.world.read(parcel, this.lockerGuard(site, parcel))).chest.stacks;
      if (!equalCounts(remaining, subtract(original, unloaded))) throw new Refusal("Intake readback differs from verified placement");
      const unloadedItems = scoped.amounts(unloaded);
      await this.finishMovement(job, {
        parcelPoint: lease.point, unloadedItems, remainingItems: scoped.amounts(remaining), unloadedAt: now(),
        ...(declared ? { storage: { stockedItems: scoped.amounts(stockedItems), quarantinedItems: scoped.amounts(quarantinedItems) } } : {}),
      }, { id: lease.id, phase: "unloaded", manifest });
    } catch (error) {
      await job.store.abortLocker(lease.id, job.id, lease.transportSide === "dropoff" ? "reserved" : "loaded");
      if (error instanceof Cancelled && await job.store.acted(job.id)) {
        await job.fail("Cancelled warehouse work needs reconciliation", true);
        return;
      }
      throw error;
    }
  }

  private async finishMovement(job: Job, payload: object, locker: LockerUpdate): Promise<void> {
    await job.save({ warehouseReport: payload, locker });
    await job.complete(payload, { locker });
  }
}
