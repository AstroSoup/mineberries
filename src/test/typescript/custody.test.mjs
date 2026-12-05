import assert from "node:assert/strict";
import { test } from "node:test";
import { Courier } from "../../../build/libs/dist/courier.js";
import { Catalog, digest, subtract } from "../../../build/libs/dist/items.js";
import { Job } from "../../../build/libs/dist/job.js";
import { Supervisor, Warehouses } from "../../../build/libs/dist/supervisor.js";
import { Cancelled, Disconnected, Refusal } from "../../../build/libs/dist/util.js";
import { pointKey } from "../../../build/libs/dist/wire.js";

const point = x => ({ world: "overworld", x, y: 64, z: 0 });
const pickup = point(3), dropoff = point(30), first = point(4), second = point(31);
const item = (material, count) => ({ material, key: material, max: 64, count, plain: true });
const cargo = [item("cobblestone", 8)];
const catalog = new Catalog([{ itemId: 42, material: "cobblestone" }]);
const task = (type, payload) => ({
  kind: "task", messageId: "ff86a318-eca0-4c56-98ed-2d58e6d869f8", schemaVersion: 1, type, payload,
});
const transport = task("courier.transport_parcel", { orderId: 73, pickupContainer: pickup, dropoffContainer: dropoff, allowFallback: false });

function fixture(t = transport) {
  const events = [], actions = [], trace = [];
  const persisted = { assigned: null, checkpoint: null, cancelled: false, fenced: false };
  const store = {
    emit: async (_task, type, payload, opts) => {
      if (opts?.assign) {
        if (persisted.cancelled) throw new Cancelled();
        persisted.assigned = opts.assign;
      }
      events.push({ type, payload, opts });
    },
    checkpoint: async (_, value) => { persisted.checkpoint = structuredClone(value); },
    cancelled: async () => persisted.cancelled,
    acted: async () => actions.length > 0,
    intent: async (_id, kind, detail, recovery) => {
      if (persisted.cancelled && !recovery) throw new Cancelled();
      actions.push({ kind, detail });
      return String(actions.length - 1);
    },
    observe: async (id, evidence, advance) => {
      actions[Number(id)].evidence = evidence;
      if (advance) persisted.checkpoint = structuredClone(advance.checkpoint);
      if (advance?.progress) events.push({ type: "PROGRESS", payload: advance.progress.payload });
    },
    actionEvidence: async (_id, kind) => actions.findLast(a => a.kind === kind),
    actionIntent: async (_id, kind) => {
      const index = actions.findLastIndex(a => a.kind === kind && !a.evidence);
      return index < 0 ? undefined : { id: String(index), detail: actions[index].detail };
    },
    fence: async () => { persisted.fenced = true; },
    leaseAt: async () => undefined,
    holdHandoffs: async () => {},
    supervisorOccupied: async () => false,
    supervisorFenced: async () => false,
  };
  const contents = new Map([[pointKey(pickup), cargo]]);
  let player = [];
  const inventory = stacks => ({ stacks: structuredClone(stacks ?? []), slots: 36 });
  const game = {
    session: {
      nickname: "courier_test", ready: () => true, player: () => ({ on: () => {}, off: () => {} }),
      onDeath: () => () => {}, onGap: () => () => {},
    },
    position: () => null,
    locker: async point => ({ point, kind: "chest", size: 27 }),
    ender: async point => ({ point, kind: "ender_chest", size: 27 }),
    nearbyEnder: p => ({ fixed: [p.x === pickup.x ? first : second], pads: [] }),
    read: async ref => {
      trace.push(`read:${ref.kind}:${ref.point.x}`);
      if (game.blocked === ref.point.x) throw new Refusal("Blocked fixture");
      if (game.disconnectAt === ref.point.x) {
        delete game.disconnectAt;
        throw new Disconnected();
      }
      return { player: inventory(player), chest: { ...inventory(contents.get(ref.kind === "ender_chest" ? "ender" : pointKey(ref.point))), slots: 27 } };
    },
    inventory: () => inventory(player),
    move: async (ref, direction, amounts, journal) => {
      if (game.disconnectBeforePut === ref.point.x && direction === "put") {
        delete game.disconnectBeforePut;
        throw new Disconnected();
      }
      journal.guard?.();
      const before = await game.read(ref);
      const id = await journal.before(before);
      const key = ref.kind === "ender_chest" ? "ender" : pointKey(ref.point);
      trace.push(`move:${direction}:${ref.kind}:${ref.point.x}`);
      if (game.interruptPickup && direction === "take" && ref.kind === "chest") {
        delete game.interruptPickup;
        contents.set(key, subtract(before.chest.stacks, [item("cobblestone", 1)]));
        throw new Disconnected();
      }
      const take = direction === "take";
      contents.set(key, take ? subtract(before.chest.stacks, amounts) : digest([...before.chest.stacks, ...amounts]));
      player = take ? digest([...player, ...amounts]) : subtract(player, amounts);
      if (game.disconnectAfterTake && take && ref.kind === "chest") {
        delete game.disconnectAfterTake;
        throw new Disconnected();
      }
      const fresh = await game.read(ref);
      await journal.verified(id, fresh);
      return fresh;
    },
    isLocker: () => true,
  };
  const settings = { handoffs: [
    { orderId: 73, direction: "pickup", point: pickup, ender: { fixed: [first], pads: [] }, fallback: [] },
    { orderId: 73, direction: "dropoff", point: dropoff, ender: { fixed: [second], pads: [] }, fallback: [] },
  ] };
  const courier = new Courier(settings, new Warehouses([]), catalog);
  const member = { world: game, row: { nickname: "courier_test" } };
  const job = () => new Job(store, { task: t, bot: persisted.assigned, checkpoint: persisted.checkpoint }, new AbortController().signal);
  return { courier, member, contents, game, store, job, events, actions, trace, persisted, settings };
}

test("drop-off Ender access is first checked on arrival; a block returns the original parcel", async () => {
  const f = fixture();
  f.game.blocked = second.x;
  await f.courier.run(transport, f.job(), f.member);
  const stowed = f.trace.indexOf(`move:put:ender_chest:${first.x}`);
  const arrival = f.trace.indexOf(`read:ender_chest:${second.x}`);
  assert.ok(stowed >= 0 && arrival > stowed, f.trace.join("\n"));
  assert.ok(f.events.some(e => e.type === "PROGRESS" && e.payload.stage === "BLOCKED1"));
  assert.deepEqual(f.events.at(-1).payload, {
    orderId: 73, courierNickname: "courier_test", disposition: "RETURNED", reason: "BLOCKED_DROPOFF",
    container: pickup, usedFallback: false,
    pickedUpItems: [{ itemId: 42, material: "cobblestone", quantity: 8 }],
    locatedItems: [{ itemId: 42, material: "cobblestone", quantity: 8 }],
    finishedAt: f.events.at(-1).payload.finishedAt,
  });
  assert.deepEqual(f.contents.get(pointKey(pickup)), cargo);
});

test("a blocked pickup leaves cargo untouched", async () => {
  const f = fixture();
  f.game.blocked = first.x;
  await f.courier.run(transport, f.job(), f.member);
  assert.equal(f.events.at(-1).payload.disposition, "NOT_PICKED_UP");
  assert.equal(f.actions.length, 0);
  assert.equal(f.trace.some(line => line.endsWith(`:${second.x}`)), false);
});

test("recovery after stow uses the original account without taking the parcel twice", async () => {
  const f = fixture();
  f.game.disconnectAt = dropoff.x;
  await assert.rejects(f.courier.run(transport, f.job(), f.member), Disconnected);
  assert.equal(f.persisted.checkpoint.phase, "stowed");
  await f.courier.run(transport, f.job(), f.member);
  assert.equal(f.events.at(-1).payload.disposition, "DELIVERED");
  assert.equal(f.actions.filter(a => a.kind === "taking").length, 1);
  assert.deepEqual(f.contents.get(pointKey(dropoff)), cargo);
});

test("an already verified delivery can finish after the same courier is offline", async () => {
  const f = fixture();
  await f.courier.run(transport, f.job(), f.member);
  const expected = f.events.at(-1).payload;
  const actions = f.actions.length;
  await f.courier.run(transport, f.job());
  assert.deepEqual(f.events.at(-1).payload, expected);
  assert.equal(f.actions.length, actions);
});

test("partial interrupted pickup is fenced, not retried or reported lost", async () => {
  const f = fixture();
  f.game.interruptPickup = true;
  await assert.rejects(f.courier.run(transport, f.job(), f.member), Disconnected);
  await f.courier.run(transport, f.job(), f.member);
  assert.equal(f.persisted.fenced, true);
  assert.equal(f.events.at(-1).payload.disposition, "UNRESOLVED");
  assert.equal(f.actions.filter(a => a.kind === "taking").length, 1);
});

test("a legacy v1 task still requires the corresponding original handoff", async () => {
  const f = fixture();
  f.settings.handoffs.pop();
  await f.courier.run(transport, f.job(), f.member);
  assert.equal(f.events.at(-1).payload.disposition, "NOT_PICKED_UP");
  assert.deepEqual(f.trace, []);
});

test("a v2 player order needs no operator handoff, moves only its manifest and merges at managed STOCK", async () => {
  const order = { ...transport, schemaVersion: 2, payload: { ...transport.payload, delivery: {
    items: [{ itemId: 42, material: "minecraft:cobblestone", quantity: 4 }],
    pickupAllocationId: null, dropoffAllocationId: null,
  } } };
  const f = fixture(order);
  f.contents.set(pointKey(dropoff), [item("cobblestone", 2)]);
  f.game.stockRole = () => "STOCK";
  const site = { warehouseId: 1, bounds: { from: dropoff, to: dropoff }, lockers: { from: dropoff, to: dropoff },
    ender: { fixed: [], pads: [] } };
  const courier = new Courier({ handoffs: [] }, new Warehouses([site]), catalog);
  await courier.run(order, f.job(), f.member);
  assert.equal(f.events.at(-1).payload.disposition, "DELIVERED");
  assert.equal(f.events.at(-1).payload.locatedItems[0].quantity, 4);
  assert.deepEqual(f.contents.get(pointKey(pickup)), [item("cobblestone", 4)]);
  assert.deepEqual(f.contents.get(pointKey(dropoff)), [item("cobblestone", 6)]);
});

function procurement(quantity) {
  const leaseId = "f0372f60-cd20-4d50-ac05-c6f9152e777c";
  const order = { ...transport, schemaVersion: 2, payload: { ...transport.payload, delivery: {
    items: [{ itemId: 42, material: "cobblestone", quantity }],
    pickupAllocationId: null, dropoffAllocationId: leaseId, purchaseAtPickup: true,
  } } };
  const site = { warehouseId: 1, bounds: { from: dropoff, to: dropoff }, lockers: { from: dropoff, to: dropoff },
    ender: { fixed: [second], pads: [] } };
  const f = fixture(order);
  f.courier = new Courier({ handoffs: [] }, new Warehouses([site]), catalog);
  f.store.bindLocker = async () => true;
  f.store.leaseById = async () => ({ id: leaseId, point: dropoff, warehouseId: 1, phase: "reserved" });
  return { ...f, run: () => f.courier.run(order, f.job(), f.member) };
}

test("P2W starts a buyout only after the full pickup is verified and leaves the excess untouched", async () => {
  const insufficient = procurement(9);
  await insufficient.run();
  assert.equal(insufficient.events.at(-1).payload.disposition, "NOT_PICKED_UP");
  assert.equal(insufficient.actions.length, 0);
  assert.equal(insufficient.events.some(e => e.payload.stage === "PICKUP2"), false);
  const full = procurement(4);
  await full.run();
  const evidence = full.events.find(e => e.payload.stage === "PICKUP2");
  assert.equal(evidence.payload.pickup.items[0].quantity, 4);
  assert.equal(evidence.payload.pickup.courierNickname, "courier_test");
  assert.deepEqual(full.events.at(-1).payload.pickup, evidence.payload.pickup);
  assert.equal(full.events.at(-1).payload.disposition, "DELIVERED");
  assert.deepEqual(full.contents.get(pointKey(pickup)), [item("cobblestone", 4)]);
});

test("a resumed P2W verifies the original pickup intent without taking cargo or emitting proof twice", async () => {
  const f = procurement(4);
  f.game.disconnectAfterTake = true;
  await assert.rejects(f.run(), Disconnected);
  assert.equal(f.persisted.checkpoint.phase, "taking");
  assert.equal(f.events.some(e => e.payload.stage === "PICKUP2"), false);
  f.persisted.cancelled = true;
  await f.run();
  assert.equal(f.actions.filter(a => a.kind === "taking").length, 1);
  assert.ok(f.actions.find(a => a.kind === "taking").evidence);
  assert.equal(f.events.filter(e => e.payload.stage === "PICKUP2").length, 1);
  assert.equal(f.events.at(-1).payload.disposition, "DELIVERED");
  assert.deepEqual(f.contents.get(pointKey(pickup)), [item("cobblestone", 4)]);
});

test("portable Ender blocks are placed and reclaimed only at approved pads", async () => {
  const f = fixture();
  const pads = new Map();
  f.game.arrive = async () => {};
  f.game.block = p => ({ name: pads.has(p.x) ? "ender_chest" : "air" });
  f.game.placeEnder = async (p, before) => { await before(); pads.set(p.x, true); f.trace.push(`place:${p.x}`); };
  f.game.reclaimEnder = async p => { assert.equal(pads.delete(p.x), true); f.trace.push(`reclaim:${p.x}`); };
  f.settings.handoffs[0].ender = { fixed: [], pads: [first] };
  f.settings.handoffs[1].ender = { fixed: [], pads: [second] };
  await f.courier.run(transport, f.job(), f.member);
  assert.equal(f.events.at(-1).payload.disposition, "DELIVERED");
  assert.deepEqual(f.trace.filter(entry => /^(place|reclaim):/.test(entry)), ["place:4", "reclaim:4", "place:31", "reclaim:31"]);
});

test("v1 intake stocks up to the attested quantity, quarantines surplus, and ignores RESUPPLY", async () => {
  const unload = task("supervisor.unload_courier_parcel", { warehouseId: 1, parcelPoint: pickup });
  const f = fixture(unload);
  const site = { warehouseId: 1, bounds: { from: point(0), to: point(20) }, lockers: { from: pickup, to: pickup } };
  const lease = { id: "allocation", warehouseId: 1, point: pickup, manifest: [{ itemId: 42, material: "cobblestone", quantity: 3 }],
    transportSide: "dropoff", disposition: "DELIVERED", phase: "reserved" };
  f.store.leaseAt = async () => lease;
  f.store.beginLocker = async () => true;
  const chests = await Promise.all(["STOCK", "QUARANTINE", "RESUPPLY"].map(async (role, i) => ({
    role, chest: await f.game.locker(point(7 + i)),
  })));
  f.game.discover = async () => ({ chests, lockers: [] });
  f.game.stockRole = (_site, ref) => chests.find(c => c.chest === ref)?.role;
  const supervisor = new Supervisor(f.game, new Warehouses([site]), catalog);
  await supervisor.run(unload, f.job());
  assert.deepEqual(f.contents.get(pointKey(point(7))), [item("cobblestone", 3)]);
  assert.deepEqual(f.contents.get(pointKey(point(8))), [item("cobblestone", 5)]);
  assert.equal(f.contents.has(pointKey(point(9))), false);
  assert.deepEqual(f.events.at(-1).payload.remainingItems, []);
});

test("v2 supervisor resumes the same verified batch after disconnect before deposit", async () => {
  const allocationId = "bcbe54fc-81a0-4dce-a0c3-85187cf10d2d";
  const manifest = [{ itemId: 42, material: "cobblestone", quantity: 8 }];
  const load = { ...task("supervisor.load_courier_parcel", { warehouseId: 1, parcelPoint: pickup, allocationId, items: manifest }),
    schemaVersion: 2 };
  const f = fixture(load);
  const stock = await f.game.locker(point(10));
  f.contents.delete(pointKey(pickup));
  f.contents.set(pointKey(stock.point), cargo);
  f.store.leaseById = async () => ({ id: allocationId, warehouseId: 1, point: pickup, phase: "reserved", reusable: true });
  f.store.beginLocker = async () => true;
  f.store.abortLocker = async () => {};
  f.game.discover = async () => ({ chests: [{ chest: stock, role: "STOCK" }], lockers: [] });
  f.game.stockRole = () => "STOCK";
  const site = { warehouseId: 1, bounds: { from: point(0), to: point(20) }, lockers: { from: pickup, to: pickup } };
  const supervisor = new Supervisor(f.game, new Warehouses([site]), catalog);
  f.game.disconnectBeforePut = pickup.x;
  await assert.rejects(supervisor.run(load, f.job()), Disconnected);
  assert.equal(f.persisted.checkpoint.transfer.step, "put");
  await supervisor.run(load, f.job());
  assert.equal(f.actions.filter(a => a.kind === "warehouse:0:take").length, 1);
  assert.deepEqual(f.contents.get(pointKey(pickup)), cargo);
  assert.deepEqual(f.events.at(-1).payload.loadedItems, manifest);
});
