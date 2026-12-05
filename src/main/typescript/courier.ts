import { inBounds, within, type EnderAccess, type Settings, type WarehouseConfig } from "./config.js";
import type { Member } from "./fleet.js";
import { Catalog, digest, equalCounts, fits, slotsRequired, subtract, type Count } from "./items.js";
import { Job } from "./job.js";
import type { Locker } from "./store.js";
import type { Warehouses } from "./supervisor.js";
import { Cancelled, Disconnected, log, now, Refusal } from "./util.js";
import { type ChestRef, type Snapshot, World } from "./world.js";
import { pointKey, samePoint, type Disposition, type ItemAmount, type ParcelResult, type PickupProof, type Point,
  type Task, type Transport } from "./wire.js";

type CourierTask = Task<"courier.transport_parcel" | "courier.deliver_order">;
type Endpoint = { point: Point; ender: EnderAccess; alternates: Point[]; site?: WarehouseConfig; lease?: Locker;
  intake?: ItemAmount[]; managed?: WarehouseConfig; playerPickup?: boolean; dynamic?: boolean };
type ReturnReason = "BLOCKED_DROPOFF" | "CANCELLATION";
const coordinates = ({ world, x, y, z }: Point): Point => ({ world, x, y, z });
type Destination = { point: Point; usedFallback: boolean; returning?: ReturnReason };
type Phase = "taking" | "held" | "stowing" | "stowed" | "withdrawing" | "at_target" | "putting" | "placed";
interface Custody {
  phase: Phase;
  cargo: Count[];
  baseline: Count[];
  chestBefore?: Count[];
  procurement?: Omit<PickupProof, "observedAt">;
  pickup?: PickupProof;
  picked: boolean;
  ender?: Point;
  target?: Destination;
  returning?: ReturnReason;
  result?: ParcelResult;
}

export class Courier {
  private readonly pads = new Set<string>();

  constructor(private readonly settings: Settings, private readonly sites: Warehouses, private readonly catalog: Catalog) {}

  parameters(task: CourierTask): Transport {
    if (task.type === "courier.transport_parcel") {
      const { orderId, pickupContainer, dropoffContainer, allowFallback, delivery } = task.payload;
      return { orderId, pickupContainer: coordinates(pickupContainer), dropoffContainer: coordinates(dropoffContainer), allowFallback,
        ...(task.schemaVersion === 2 && delivery ? { delivery } : {}) };
    }
    // Legacy work never searches arbitrary blocks for a substitute.
    return {
      orderId: task.payload.orderId, pickupContainer: coordinates(task.payload.pickupContainer),
      dropoffContainer: coordinates(task.payload.dropoffContainer ?? task.payload.dropoffPoint), allowFallback: true,
    };
  }

  async run(task: CourierTask, job: Job, member?: Member): Promise<void> {
    const route = this.parameters(task);
    const nickname = member?.row.nickname ?? job.bot;
    let state = (job.previous as Custody | null | undefined) ?? undefined;
    // A verified terminal observation is durable even if the courier cannot log in again.
    if (state?.result) { await this.finish(job, state.result); return; }
    if (state?.phase === "placed" && nickname) { await this.finish(job, this.departed(route, nickname, state)); return; }
    if (!nickname) {
      if (!await job.cancelled()) throw new Refusal("No courier is assigned");
      if (task.type === "courier.deliver_order") throw new Cancelled();
      await this.finish(job, this.result(route, null, "NOT_PICKED_UP", route.pickupContainer, undefined, [], "CANCELLATION"));
      return;
    }
    if (!member) {
      if (!job.previous && await job.cancelled()) {
        if (task.type === "courier.deliver_order") throw new Cancelled();
        await this.finish(job, this.result(route, nickname, "NOT_PICKED_UP", route.pickupContainer, undefined, [], "CANCELLATION"));
        return;
      }
      throw new Disconnected();
    }
    const game = member.world;
    let assigned = !!job.bot;
    let inProgress = false;
    let progress = Promise.resolve();
    const sample = () => {
      if (!inProgress || !game.session.ready()) return;
      const position = game.position();
      if (!position) return;
      progress = progress.then(() => job.progress(`POS1|${position.x.toFixed(2)}|${position.y.toFixed(2)}|${position.z.toFixed(2)}|${position.world}`))
        .catch(() => {});
    };
    const timer = setInterval(sample, 8000);
    const onDeath = game.session.onDeath(() => {
      if (inProgress) progress = progress.then(() => job.progress("DEATH1")).catch(() => {});
    });
    const complete = async (report: ParcelResult) => {
      const result: ParcelResult = state?.pickup ? { ...report, pickup: state.pickup } : report;
      if (state) {
        state.result = result;
        await job.save(state);
      }
      inProgress = false;
      await progress;
      await this.finish(job, result);
    };
    try {
      if (!assigned) {
        await job.accepted(nickname, true);
        assigned = true;
      }
      inProgress = true;
      if (!state) await job.check();
      if (!Number.isSafeInteger(route.orderId) || route.pickupContainer.world !== route.dropoffContainer.world ||
          samePoint(route.pickupContainer, route.dropoffContainer)) {
        throw new Refusal("Route is not a supported same-world handoff");
      }
      const pickup = await this.endpoint(job, route, "pickup");
      const dropoff = await this.endpoint(job, route, "dropoff");
      if (pickup.site && dropoff.site) throw new Refusal("Warehouse-to-warehouse transport is not supported");
      if (route.delivery?.purchaseAtPickup && (pickup.lease || !dropoff.lease)) {
        throw new Refusal("Pickup purchase requires a player origin and warehouse allocation");
      }
      if (dropoff.site && !route.delivery) {
        if (!pickup.intake) throw new Refusal("v1 intake has no operator-attested declaration");
        this.catalog.manifest(pickup.intake);
      }
      if (route.delivery) await job.store.holdHandoffs(job.id, [pickup, dropoff].filter(p => !p.lease).map(p => p.point));
      for (const [endpoint, side] of [[pickup, "pickup"], [dropoff, "dropoff"]] as const) {
        if (endpoint.lease && !await job.store.bindLocker(endpoint.lease.id, job.id, route.orderId, side,
          side === "dropoff" ? route.delivery?.items ?? pickup.intake ?? null : null)) {
          throw new Refusal("Warehouse locker is not leased to this work");
        }
      }
      if (state) {
        const resolved = await this.reconcile(game, job, route, pickup, dropoff, state, nickname);
        if (resolved) { await complete(resolved); return; }
      } else {
        // Ender availability at the destination is deliberately not checked before travelling there.
        const original = await this.readParcel(game, pickup);
        if (original.view.chest.stacks.length === 0) {
          await complete(this.result(route, nickname, "EMPTY_PICKUP", pickup.point));
          return;
        }
        const observed = digest(original.view.chest.stacks);
        const cargo = route.delivery && !pickup.lease ? this.selectCargo(observed, route.delivery.items) : observed;
        if (pickup.lease && !this.matchesManifest(cargo, route.delivery?.items ?? pickup.lease.manifest ?? [])) {
          throw new Refusal("Warehouse pickup differs from its verified load");
        }
        if (slotsRequired(cargo) > 27 || !fits(original.view.player, cargo)) {
          throw new Refusal("Parcel exceeds available Ender or player inventory capacity");
        }
        await this.withEnder(game, job, pickup, false, () => !state || ["held", "stowed"].includes(state.phase),
          async ender => {
            const storage = await game.read(ender);
            if (storage.chest.stacks.length || !fits(storage.player, cargo)) {
              throw new Refusal("Courier's Ender storage is not empty or the parcel will not fit");
            }
            const custody: Custody = { phase: "taking", cargo, baseline: digest(storage.player.stacks), picked: false };
            if (route.delivery?.purchaseAtPickup) custody.procurement = {
              orderId: route.orderId, courierNickname: nickname, container: pickup.point,
              items: this.catalog.withManifest(route.delivery.items).amounts(cargo),
            };
            state = custody;
            await this.move(game, job, original.ref, custody, "take", "taking", "held", false,
              this.guard(game, pickup, original.ref), !!route.delivery && !pickup.lease);
            if (!custody.pickup) await job.progress("PICKUP1");
            custody.ender = ender.point;
            await this.move(game, job, ender, custody, "put", "stowing", "stowed", true);
          });
      }
      if (!state) throw new Error("Courier has no custody checkpoint");
      if (state.phase === "held") {
        const custody = state;
        await this.withEnder(game, job, pickup, true, () => custody.phase === "stowed", async ender => {
          custody.ender = ender.point;
          await this.move(game, job, ender, custody, "put", "stowing", "stowed", true);
        });
      }
      if (state.phase === "at_target" && state.target) {
        const target = this.destination(pickup, dropoff, route, state.target);
        const ref = await game.locker(target.point);
        await this.move(game, job, ref, state, "put", "putting", "placed", true, this.guard(game, target, ref), !!target.dynamic && !target.lease);
        await complete(this.departed(route, nickname, state));
        return;
      }
      if (state.phase !== "stowed") throw new Refusal("Parcel custody cannot be reconciled");

      const candidates = [dropoff.point, ...(route.allowFallback && !dropoff.site ? dropoff.alternates : [])]
        .filter(point => !samePoint(point, pickup.point));
      for (const point of candidates) {
        if (state.returning || (!state.pickup && await job.cancelled())) break;
        try {
          const target = { point, usedFallback: !samePoint(point, dropoff.point) };
          await this.drop(game, job, { ...dropoff, point }, state, target);
          await complete(this.departed(route, nickname, state));
          return;
        } catch (error) {
          // A blocked destination is recoverable only while the cargo is still verified stowed.
          if ((error instanceof Refusal || error instanceof Cancelled) && state.phase === "stowed") continue;
          throw error;
        }
      }
      const reason = state.returning ?? (!state.pickup && await job.cancelled() ? "CANCELLATION" : "BLOCKED_DROPOFF");
      if (!state.returning && reason === "BLOCKED_DROPOFF") await job.progress("BLOCKED1");
      state.returning = reason;
      await job.save(state);
      await this.drop(game, job, pickup, state, { point: pickup.point, usedFallback: false, returning: reason });
      await complete(this.departed(route, nickname, state));
    } catch (error) {
      if (error instanceof Disconnected || job.signal.aborted || (assigned && !game.session.ready())) {
        throw new Disconnected();
      }
      if (!(error instanceof Refusal || error instanceof Cancelled)) throw error;
      if (!assigned && error instanceof Cancelled && task.type === "courier.deliver_order") throw error;
      const untouched = !state || (!state.picked && !await job.store.actionEvidence(job.id, "taking"));
      if (untouched) {
        const cancelled = error instanceof Cancelled || await job.cancelled();
        await complete(this.result(route, assigned ? nickname : null, "NOT_PICKED_UP", route.pickupContainer,
          undefined, [], cancelled ? "CANCELLATION" : "NONE"));
      } else {
        await job.store.fence(nickname);
        await complete(this.result(route, nickname, "UNRESOLVED", null, state?.picked ? state.cargo : undefined,
          state?.phase === "stowed" ? state.cargo : []));
      }
    } finally {
      inProgress = false;
      clearInterval(timer);
      onDeath();
      await progress;
    }
  }

  hasFinalProof(checkpoint: unknown): boolean {
    const state = checkpoint as Custody | null | undefined;
    return !!state && (!!state.result || state.phase === "placed");
  }

  private async endpoint(job: Job, route: Transport, direction: "pickup" | "dropoff"): Promise<Endpoint> {
    const point = direction === "pickup" ? route.pickupContainer : route.dropoffContainer;
    const site = this.sites.at(point);
    if (route.delivery) {
      const generation = direction === "pickup" ? route.delivery.pickupAllocationId : route.delivery.dropoffAllocationId;
      if (generation !== null) {
        const lease = await job.store.leaseById(generation.toLowerCase());
        if (!site || !lease || lease.phase === "released" || lease.warehouseId !== site.warehouseId ||
            !samePoint(lease.point, point) || !inBounds(point, site.lockers)) {
          throw new Refusal("Endpoint does not match its warehouse allocation generation");
        }
        return { point, site, lease, ender: site.ender, alternates: [], dynamic: true };
      }
      if (site && (await job.store.leaseAt(point))) throw new Refusal("Player endpoint is a reserved warehouse parcel");
      return { point, ender: site?.ender ?? { fixed: [], pads: [] }, alternates: [], dynamic: true,
        ...(site ? { managed: site, playerPickup: direction === "pickup" } : {}) };
    }
    if (site) {
      const lease = await job.store.leaseAt(point);
      if (!inBounds(point, site.lockers) || lease?.warehouseId !== site.warehouseId || lease.phase === "released" || lease.reusable) {
        throw new Refusal("Endpoint is not a leased warehouse parcel locker");
      }
      return { point: lease.point, site, lease, ender: site.ender, alternates: [] };
    }
    const approved = this.settings.handoffs.find(h => h.orderId === route.orderId && h.direction === direction && samePoint(h.point, point));
    if (!approved) throw new Refusal("Player handoff is not approved for this order");
    return { point: approved.point, ender: approved.ender, alternates: approved.fallback,
      ...(approved.intake ? { intake: approved.intake } : {}) };
  }

  private guard(game: World, endpoint: Endpoint, ref: ChestRef): () => void {
    return () => {
      if (endpoint.site && !game.isLocker(endpoint.site, ref)) throw new Refusal("Warehouse locker was relabelled");
      if (endpoint.managed && (endpoint.playerPickup || game.stockRole(endpoint.managed, ref) !== "STOCK")) {
        throw new Refusal("Only signed STOCK can be used as a player destination inside a warehouse");
      }
    };
  }

  private async readParcel(game: World, endpoint: Endpoint) {
    const ref = await game.locker(endpoint.point);
    return { ref, view: await game.read(ref, this.guard(game, endpoint, ref)) };
  }

  private async drop(game: World, job: Job, endpoint: Endpoint, state: Custody, target: Destination): Promise<void> {
    const { ref, view } = await this.readParcel(game, endpoint);
    const merge = !!endpoint.dynamic && !endpoint.lease;
    if ((!merge && view.chest.stacks.length) || !fits(view.chest, state.cargo)) {
      throw new Refusal("Destination does not have room for the parcel");
    }
    const continueInCustody = !!target.returning || !!state.pickup;
    if (!continueInCustody) await job.check();
    await this.withEnder(game, job, endpoint, continueInCustody, () => state.phase === "placed" || state.phase === "stowed",
      async ender => {
        state.ender = ender.point;
        state.target = target;
        await this.move(game, job, ender, state, "take", "withdrawing", "at_target", continueInCustody);
        // Once withdrawal begins, finish this handoff at its safe point even if cancellation races it.
        try {
          await this.move(game, job, ref, state, "put", "putting", "placed", true, this.guard(game, endpoint, ref), merge);
        } catch (error) {
          // Only re-stow if delivery never reached a write intent and all cargo is still verified held.
          if (!(error instanceof Refusal) || state.phase !== "at_target") throw error;
          await this.move(game, job, ender, state, "put", "stowing", "stowed", true);
          throw error;
        }
      });
  }

  private async move(game: World, job: Job, ref: ChestRef, state: Custody, direction: "take" | "put", phase: Phase, next: Phase,
    recovery: boolean, guard?: () => void, sharedContents = false): Promise<void> {
    const journal = job.move(phase, ref.point, recovery, guard);
    const previous = state.phase;
    await game.move(ref, direction, state.cargo, {
      ...journal,
      before: async snapshot => {
        if (direction === "take") {
          if (!sharedContents && !equalCounts(snapshot.chest.stacks, state.cargo)) throw new Refusal("Source no longer contains exactly the parcel");
          state.baseline = digest(snapshot.player.stacks);
        } else if ((!sharedContents && snapshot.chest.stacks.length) || !equalCounts(snapshot.player.stacks, [...state.baseline, ...state.cargo])) {
          throw new Refusal("Destination or held cargo differs from verified custody");
        }
        state.chestBefore = digest(snapshot.chest.stacks);
        state.phase = phase;
        await job.save(state);
        try { return await journal.before(snapshot); }
        catch (error) {
          if (error instanceof Cancelled) {
            state.phase = previous;
            await job.save(state);
          }
          throw error;
        }
      },
      verified: (id, snapshot) => this.confirmMove(job, id, state, phase, next, snapshot),
    });
  }

  private async confirmMove(job: Job, id: string, state: Custody, phase: Phase, next: Phase, snapshot: Snapshot): Promise<void> {
    const confirmed: Custody = { ...state, phase: next, picked: true };
    const pickup = phase === "taking" && state.procurement ? { ...state.procurement, observedAt: now() } : undefined;
    if (pickup) confirmed.pickup = pickup;
    await job.store.observe(id, { chest: digest(snapshot.chest.stacks), player: digest(snapshot.player.stacks) },
      { taskId: job.id, checkpoint: confirmed,
        ...(pickup ? { progress: { type: job.task.type, payload: { stage: "PICKUP2", pickup } } } : {}),
      });
    Object.assign(state, confirmed);
  }

  private async reconcile(game: World, job: Job, route: Transport, pickup: Endpoint, dropoff: Endpoint, state: Custody,
    nickname: string): Promise<ParcelResult | undefined> {
    if (state.phase === "taking") {
      const { view } = await this.readParcel(game, pickup);
      const original = state.chestBefore ?? state.cargo;
      if (equalCounts(view.chest.stacks, original) && equalCounts(view.player.stacks, state.baseline)) {
        return this.result(route, nickname, "NOT_PICKED_UP", pickup.point, undefined, [], await job.cancelled() ? "CANCELLATION" : "NONE");
      }
      if (!equalCounts(view.chest.stacks, subtract(original, state.cargo)) ||
          !equalCounts(view.player.stacks, [...state.baseline, ...state.cargo])) {
        throw new Refusal("Interrupted pickup cannot be verified");
      }
      const intent = await job.store.actionIntent(job.id, "taking");
      if (!intent) throw new Refusal("Verified inventory change is missing its pickup intent");
      await this.confirmMove(job, intent.id, state, "taking", "held", view);
      if (!state.pickup) await job.progress("PICKUP1");
    } else if ((state.phase === "stowing" || state.phase === "withdrawing") && state.ender) {
      const ender = await game.ender(state.ender);
      const view = await game.read(ender);
      if (equalCounts(view.chest.stacks, state.cargo) && equalCounts(view.player.stacks, state.baseline)) state.phase = "stowed";
      else if (!view.chest.stacks.length && equalCounts(view.player.stacks, [...state.baseline, ...state.cargo])) {
        state.phase = state.phase === "stowing" ? "held" : "at_target";
      } else throw new Refusal("Interrupted Ender handoff cannot be verified");
    } else if (state.phase === "putting" && state.target) {
      const original = state.chestBefore ?? [];
      const expected = [...original, ...state.cargo];
      const confirmed = await job.store.actionEvidence<{ chest: Count[]; player: Count[] }>(job.id, "putting");
      if (confirmed?.evidence && equalCounts(confirmed.evidence.chest, expected) && equalCounts(confirmed.evidence.player, state.baseline)) {
        return this.departed(route, nickname, state);
      }
      const { view } = await this.readParcel(game, this.destination(pickup, dropoff, route, state.target));
      if (equalCounts(view.chest.stacks, expected) && equalCounts(view.player.stacks, state.baseline)) {
        return this.departed(route, nickname, state);
      }
      if (!equalCounts(view.chest.stacks, original) || !equalCounts(view.player.stacks, [...state.baseline, ...state.cargo])) {
        throw new Refusal("Interrupted drop-off cannot be verified");
      }
      state.phase = "at_target";
    }
    await job.save(state);
  }

  private destination(pickup: Endpoint, dropoff: Endpoint, route: Transport, target: Destination): Endpoint {
    if (target.returning && samePoint(pickup.point, target.point)) return pickup;
    if (!target.returning && (samePoint(dropoff.point, target.point) ||
      (route.allowFallback && !dropoff.site && dropoff.alternates.some(p => samePoint(p, target.point))))) {
      return { ...dropoff, point: target.point };
    }
    throw new Refusal("Recorded destination is no longer approved");
  }

  private async withEnder<T>(game: World, job: Job, endpoint: Endpoint, recovery: boolean, safeToReclaim: () => boolean,
    work: (ref: ChestRef) => Promise<T>): Promise<T> {
    const nearby = endpoint.dynamic ? game.nearbyEnder(endpoint.point) : { fixed: [], pads: [] };
    for (const point of [...endpoint.ender.fixed, ...nearby.fixed].filter(p => within(p, endpoint.point, 16))) {
      let ender: ChestRef;
      try { ender = await game.ender(point); await game.read(ender); }
      catch (error) { if (error instanceof Refusal) continue; throw error; }
      return work(ender);
    }
    for (const point of [...endpoint.ender.pads, ...nearby.pads].filter(p => within(p, endpoint.point, 16))) {
      const key = pointKey(point);
      if (this.pads.has(key)) continue;
      this.pads.add(key);
      let placed = false;
      let intactSession = true;
      const off = game.session.onGap(() => { intactSession = false; });
      let offBlock: (() => void) | undefined;
      try {
        await game.arrive(point);
        const placement = `place:${key}`;
        const previous = await job.store.actionEvidence<{ placed: boolean }>(job.id, placement);
        const block = game.block(point);
        if (block?.name === "air") {
          if (previous && !previous.evidence) continue; // An uncertain placement is never replayed.
          let action: string | undefined;
          try {
            await game.placeEnder(point, async () => { action = await job.before(placement, { point }, recovery); });
            if (!action) throw new Error("Portable chest was placed without a journal entry");
            placed = true;
            await job.store.observe(action, { placed: true });
            const bot = game.session.player();
            const onBlock = (before: { position: { x: number; y: number; z: number }; stateId: number } | null,
              after: { position: { x: number; y: number; z: number }; stateId: number } | null) => {
              const pos = before?.position ?? after?.position;
              if (pos?.x === point.x && pos.y === point.y && pos.z === point.z && before?.stateId !== after?.stateId) intactSession = false;
            };
            bot.on("blockUpdate", onBlock);
            offBlock = () => { bot.off("blockUpdate", onBlock); };
          } catch (error) {
            if (action) await job.store.fence(game.session.nickname);
            if (error instanceof Refusal) continue;
            throw error;
          }
        } else if (block?.name !== "ender_chest" || !previous?.evidence?.placed) continue;
        let ender: ChestRef;
        try { ender = await game.ender(point); await game.read(ender); }
        catch (error) { if (error instanceof Refusal) continue; throw error; }
        return await work(ender);
      } finally {
        try {
          if (placed && intactSession && !job.signal.aborted && safeToReclaim() && game.session.ready()) {
            const id = await job.before("reclaim_ender", { point }, true);
            if (intactSession) {
              await game.reclaimEnder(point, () => intactSession && !job.signal.aborted);
              await job.store.observe(id, { recovered: true });
            } else throw new Refusal("Portable Ender Chest changed before reclaim");
          } else if (placed) {
            await job.store.fence(game.session.nickname);
            log("portable_ender_needs_reconciliation", { task: job.id });
          }
        } catch {
          await job.store.fence(game.session.nickname);
          log("portable_ender_needs_reconciliation", { task: job.id });
        } finally { offBlock?.(); off(); this.pads.delete(key); }
      }
    }
    throw new Refusal("Ender Chest access is blocked at this handoff");
  }

  private matchesManifest(cargo: Count[], expected: ItemAmount[]): boolean {
    const scoped = this.catalog.withManifest(expected);
    const manifest = scoped.manifest(expected);
    const actual = scoped.amounts(cargo);
    return actual.length === manifest.size && actual.every(i =>
      i.itemId !== null && manifest.get(i.material)?.itemId === i.itemId && manifest.get(i.material)?.quantity === i.quantity);
  }

  private selectCargo(observed: Count[], items: ItemAmount[]): Count[] {
    const manifest = this.catalog.withManifest(items).manifest(items);
    const cargo = observed.flatMap(item => {
      const count = item.plain ? Math.min(item.count, manifest.get(item.material)?.quantity ?? 0) : 0;
      return count ? [{ ...item, count }] : [];
    });
    if (!this.matchesManifest(cargo, items)) {
      throw new Refusal("Pickup does not contain the declared parcel");
    }
    return cargo;
  }

  private departed(route: Transport, nickname: string, state: Custody): ParcelResult {
    const target = state.target;
    if (!target) throw new Error("Verified delivery is missing its destination");
    return { ...this.result(route, nickname, target.returning ? "RETURNED" : "DELIVERED", target.point,
      state.cargo, state.cargo, target.returning ?? "NONE", target.usedFallback), ...(state.pickup ? { pickup: state.pickup } : {}) };
  }

  private result(route: Transport, nickname: string | null, disposition: Disposition, point: Point | null,
    picked: Count[] = [], located: Count[] = [], reason: ParcelResult["reason"] = "NONE", usedFallback = false): ParcelResult {
    const catalog = route.delivery ? this.catalog.withManifest(route.delivery.items) : this.catalog;
    return {
      orderId: route.orderId, courierNickname: nickname, disposition, reason, container: point, usedFallback,
      pickedUpItems: catalog.amounts(picked), locatedItems: catalog.amounts(located), finishedAt: now(),
    };
  }

  private async finish(job: Job, result: ParcelResult): Promise<void> {
    if (job.task.type === "courier.deliver_order") {
      if (result.disposition === "UNRESOLVED") await job.fail("Legacy parcel custody is unresolved", true);
      else await job.complete({
        orderId: result.orderId, outcome: result.disposition === "DELIVERED" ? "DELIVERED" : "DROPOFF_BLOCKED",
        dropoffContainer: result.disposition === "DELIVERED" ? result.container : null,
        usedFallbackContainer: result.usedFallback, movedItems: result.disposition === "DELIVERED" ? result.locatedItems : [],
        finishedAt: result.finishedAt,
      }, { disposition: result.disposition });
    } else await job.complete(result, { disposition: result.disposition });
  }
}
