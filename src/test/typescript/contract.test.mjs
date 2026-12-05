import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { test } from "node:test";
import { decodeMessage, results, verifyEvent } from "../../../build/libs/dist/wire.js";
import { asCents, parseReceipt } from "../../../build/libs/dist/banker.js";
import { parseSettings } from "../../../build/libs/dist/config.js";
import { Catalog, describe, digest, fits } from "../../../build/libs/dist/items.js";
import { gearShortfall, neededGear } from "../../../build/libs/dist/fleet.js";
import { SecretBox } from "../../../build/libs/dist/store.js";
import { chestTitle, signRole } from "../../../build/libs/dist/world.js";

const examples = new URL("../../../documentation/schemas/examples/", import.meta.url);

test("every documented task, cancel and event example is handled by the wire definitions", () => {
  const types = new Set();
  for (const filename of readdirSync(examples)) {
    const bytes = readFileSync(new URL(filename, examples));
    if (filename.startsWith("task.") || filename.startsWith("cancel.")) {
      const message = decodeMessage(bytes);
      assert.ok(message, filename);
      if (message.kind === "task") types.add(message.type);
    }
    if (filename.startsWith("event.")) {
      const type = Object.keys(results).find(key => filename.includes(`.${key}.`));
      assert.ok(type, filename);
      assert.doesNotThrow(() => verifyEvent(type, JSON.parse(bytes)), filename);
    }
  }
  assert.deepEqual(types, new Set(Object.keys(results)));
});

test("reject malformed frames and mismatched result types without logging payloads", () => {
  assert.equal(decodeMessage(Buffer.from([0xff])), undefined);
  assert.equal(decodeMessage(Buffer.from("[]")), undefined);
  const payment = readFileSync(new URL("event.completed.banker.send_payment.json", examples));
  assert.throws(() => verifyEvent("banker.collect_payment", JSON.parse(payment)), /invalid contract event/);
  const pickup = JSON.parse(readFileSync(new URL("event.progress.courier.transport_parcel.pickup.json", examples)));
  delete pickup.payload.pickup;
  assert.throws(() => verifyEvent("courier.transport_parcel", pickup), /invalid contract event/);
  const buyout = JSON.parse(readFileSync(new URL("task.courier.transport_parcel.v2-buyout.json", examples)));
  buyout.payload.delivery.dropoffAllocationId = null;
  assert.equal(decodeMessage(Buffer.from(JSON.stringify(buyout))), undefined);
});

test("only exact GemsEconomy system notices can produce receipts", () => {
  const notice = { text: "GemsEconomy> You were paid 1,234.56 BlockCoins from Buyer_01.", position: "system", sender: null };
  assert.deepEqual(parseReceipt(notice), { side: "incoming", peer: "buyer_01", cents: 123456 });
  assert.equal(parseReceipt({ ...notice, position: "chat" }), undefined);
  assert.equal(parseReceipt({ ...notice, sender: "Buyer_01" }), undefined);
  assert.equal(parseReceipt({ ...notice, text: notice.text.replace("BlockCoins", "OtherCoins") }), undefined);
  assert.equal(asCents("0.01"), 1);
  for (const input of ["1.001", "1,44.25", "1e0", "0.00", "10000000000.00", "1.1.1"]) assert.equal(asCents(input), undefined);
});

test("sign roles and titles do not recognize GEAR, custom names or shop menus", () => {
  assert.equal(signRole("[Mineberries]\nRESUPPLY\n"), "RESUPPLY");
  assert.equal(signRole("[Mineberries]\nGEAR"), undefined);
  assert.equal(signRole("[QuickShop]\nSTOCK"), undefined);
  assert.equal(chestTitle({ type: "compound", value: { translate: { type: "string", value: "container.enderchest" } } }), "container.enderchest");
  assert.equal(chestTitle('{"text":"Chest"}'), undefined);
});

test("stack capacity, Silk Touch durability, and resupply preserve item identity", () => {
  const ordinary = describe({ name: "cobblestone", count: 33, stackSize: 64, slot: 0, metadata: 0, nbt: null }, 19);
  assert.equal(fits({ slots: 1, stacks: [ordinary] }, [{ ...ordinary, count: 31 }]), true);
  assert.equal(fits({ slots: 1, stacks: [ordinary] }, [{ ...ordinary, count: 32 }]), false);
  const pickaxe = describe({
    name: "diamond_pickaxe", count: 1, stackSize: 1, slot: 10, maxDurability: 1561, durabilityUsed: 1500,
    components: [{ type: "enchantments", data: { enchantments: [{ id: 19, level: 1 }] } }],
  }, 19);
  assert.equal(pickaxe.silkUses, 61);
  const ender = { ...ordinary, key: "ender_chest", material: "ender_chest", count: 16 };
  const gear = { enderChests: 1, minFood: 0, food: "cooked_beef", pickaxeUses: 8 };
  const empty = { stacks: [], slots: 36 };
  const chosen = neededGear(empty, { slots: 27, stacks: [ender, pickaxe, ordinary] }, gear);
  assert.deepEqual(chosen.map(i => [i.material, i.count]), [["ender_chest", 1], ["diamond_pickaxe", 1]]);
  assert.deepEqual(gearShortfall({ stacks: [ender, pickaxe], slots: 36 }, gear), { chests: 0, food: 0, pickaxe: false });
  const catalog = new Catalog([{ itemId: 1, material: "cobblestone" }]);
  const renamed = describe({ ...ordinary, name: "cobblestone", stackSize: 64,
    components: [{ type: "custom_name", data: { text: "fixture" } }] }, 19);
  assert.notEqual(renamed.key, ordinary.key);
  assert.equal(digest([ordinary, renamed]).length, 2);
  assert.ok(catalog.amounts([ordinary, renamed]).some(item => item.itemId === null));
});

test("operator handoffs cannot overlap warehouse roles, cross fallback range or alias a world", () => {
  const point = (x, z) => ({ world: "overworld", x, y: 64, z });
  const settings = {
    server: { host: "localhost", worlds: { overworld: "minecraft:overworld" } },
    banker: { nickname: "bank_test", passwordEnv: "BANK_PASSWORD" },
    supervisor: { nickname: "warehouse_test", passwordEnv: "WAREHOUSE_PASSWORD" },
    warehouses: [{ warehouseId: 1, entrance: point(0, 0), bounds: { from: point(0, 0), to: point(10, 10) },
      lockers: { from: point(9, 9), to: point(10, 10) } }],
    catalog: [{ material: "minecraft:cobblestone", itemId: 1 }],
  };
  assert.equal(parseSettings(settings).catalog[0].material, "cobblestone");
  const handoff = { orderId: 1, direction: "dropoff", point: point(20, 0) };
  assert.throws(() => parseSettings({ ...settings, handoffs: [{ ...handoff, point: point(1, 1) }] }));
  assert.throws(() => parseSettings({ ...settings, handoffs: [{ ...handoff, fallback: [point(29, 0)] }] }));
  assert.throws(() => parseSettings({ ...settings, server: { host: "localhost", worlds: {
    overworld: "minecraft:overworld", other: "minecraft:overworld",
  } } }));
  assert.equal(parseSettings(JSON.parse(readFileSync("config/service-b.example.json", "utf8"))).warehouses.length, 1);
  const [live] = parseSettings(JSON.parse(readFileSync("config/service-b.test.json", "utf8"))).warehouses;
  assert.deepEqual(live.bounds, { from: { world: "overworld", x: 318, y: 63, z: -209 },
    to: { world: "overworld", x: 321, y: 63, z: -205 } });
});

test("at-rest encryption authenticates the task or account it belongs to", () => {
  const box = new SecretBox(Buffer.alloc(32, 17));
  const value = "000001";
  const first = box.seal("task:a", value);
  assert.equal(first.includes(value), false);
  assert.notDeepEqual(first, box.seal("task:a", value));
  assert.equal(box.open("task:a", first), value);
  assert.throws(() => box.open("task:b", first));
});
