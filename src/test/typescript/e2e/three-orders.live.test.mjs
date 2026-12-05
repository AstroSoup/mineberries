import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { setTimeout as wait } from "node:timers/promises";
import { test } from "node:test";
import { TestApi, required } from "../../../../docker/test-stand/client.mjs";
import { Session } from "../../../../build/libs/dist/bot.js";
import { World } from "../../../../build/libs/dist/world.js";
import { parseReceipt } from "../../../../build/libs/dist/banker.js";
import { validPassword } from "../../../../build/libs/dist/config.js";

const playerPoint = { world: "overworld", x: 200, y: 63, z: -176 };
const stockPoint = { world: "overworld", x: 321, y: 63, z: -209 };
const live = process.env.MB_LIVE_E2E === "1";

async function until(label, check, timeout = 180_000) {
  const deadline = Date.now() + timeout;
  do {
    const result = await check();
    if (result) return result;
    await wait(650);
  } while (Date.now() < deadline);
  throw new Error(`Timed out waiting for ${label}`);
}

async function payload(api, id, status) {
  return until(`order ${id} to reach ${status}`, async () => {
    const detail = await api.request(`/orders/${id}`);
    if (detail.order.status === status) return detail;
    assert.ok(!["CANCELLED", "REVIEW", "CARGO_LOST"].includes(detail.order.status), `Order ${id} entered ${detail.order.status}`);
  });
}

async function financial(api, id, kind, cents) {
  const entries = await until(`confirmed ${kind} on order ${id}`, async () => {
    const rows = await api.request(`/orders/${id}/payment`);
    const matching = rows.filter(p => p.kind === kind);
    assert.ok(matching.length <= 1, `Duplicate ${kind} on order ${id}`);
    assert.ok(matching.every(p => !["DECLINED", "LATE", "UNKNOWN"].includes(p.state)), `Unconfirmed ${kind} on order ${id}`);
    return matching[0]?.state === "CONFIRMED" ? rows : undefined;
  });
  assert.equal(Math.round(entries.find(p => p.kind === kind).amount * 100), cents);
  return entries;
}

function listen(session) {
  const notices = [];
  const stop = session.onNotice(n => {
    if (notices.length === 100) notices.shift();
    notices.push(n);
  });
  return { notices, stop };
}

async function pay(session, inbox, banker, amount, requestedSince) {
  const cents = Math.round(amount * 100);
  const message = `/gpay ${banker} ${(cents / 100).toFixed(2)} BlockCoins`;
  await until("the actual banker payment prompt", () => inbox.notices.some(n =>
    n.at >= requestedSince && n.sender == null && new RegExp(`^${banker} whispers to you: `, "i").test(n.text) &&
    n.text.endsWith(`Mineberries payment: ${message}`)), 40_000);
  const issued = Date.now();
  session.player().chat(message);
  await until("GemsEconomy to accept one payment", () => {
    const observations = inbox.notices.filter(n => n.at >= issued && n.position === "system" && n.sender == null);
    assert.ok(!observations.some(n => /^GemsEconomy>.*(?:permission|enough|valid amount)/i.test(n.text)),
      "Ordinary payer rejected by GemsEconomy; check gemseconomy.command.pay.blockcoins and balance");
    return observations.some(n => {
      const result = parseReceipt(n);
      return result?.side === "outgoing" && result.peer === banker.toLowerCase() && result.cents === cents;
    });
  }, 15_000);
}

async function stoneAt(session, point) {
  const world = new World(session);
  const { chest } = await world.read(await world.locker(point));
  return chest.stacks.filter(i => i.material === "stone" && i.plain).reduce((sum, i) => sum + i.count, 0);
}

test("live Paper: buy 128 stone, sell back 64, then send 64 to the warehouse STOCK chest",
  { skip: !live, timeout: 15 * 60_000 }, async t => {
    const roles = ["BOT_BANKER", "BOT_SUPERVISOR", "TEST_COURIER", "TEST_PLAYER", "TEST_BUYER"];
    const missing = roles.filter(role => !process.env[`${role}_PASSWORD`]).map(role => `${role}_PASSWORD`);
    assert.ok(!missing.length, `Set live AuthMe passwords for: ${missing.join(", ")}`);
    const nicknames = roles.map(role => required(`${role}_NICKNAME`));
    assert.ok(nicknames.every(n => /^[A-Za-z0-9_]{3,16}$/.test(n)), "Invalid live test nickname");
    assert.equal(new Set(nicknames.map(n => n.toLowerCase())).size, roles.length, "Use five distinct non-OP accounts");
    for (const role of roles) assert.ok(validPassword(required(`${role}_PASSWORD`)), `Invalid ${role}_PASSWORD`);
    assert.ok(!process.env.DEBUG && !process.env.DEBUG_MINECRAFT_PROTOCOL, "Unset protocol debug flags for live testing");

    const server = { host: required("BOT_MC_HOST"), port: Number(process.env.BOT_MC_PORT ?? 25565),
      worlds: { overworld: "minecraft:overworld" } };
    const platformPassword = required("TEST_PLATFORM_PASSWORD");
    const p1 = new Session(server, { nickname: required("TEST_PLAYER_NICKNAME"), password: required("TEST_PLAYER_PASSWORD") });
    const p2 = new Session(server, { nickname: required("TEST_BUYER_NICKNAME"), password: required("TEST_BUYER_PASSWORD") });
    const a = new TestApi(required("TEST_API_URL")), b = new TestApi(required("TEST_API_URL"));
    assert.equal(a.base.protocol, "https:");
    const banker = required("BOT_BANKER_NICKNAME");
    const courier = required("TEST_COURIER_NICKNAME");
    await until("Service B (database, broker, banker and supervisor) to become ready", async () => {
      const health = await fetch(`http://127.0.0.1:${process.env.TEST_B_HEALTH_PORT ?? 8091}/health`,
        { signal: AbortSignal.timeout(2000) }).catch(() => null);
      return health?.ok;
    }, 45_000);
    const one = listen(p1), two = listen(p2);
    t.after(async () => { one.stop(); two.stop(); await Promise.all([p1.stop(), p2.stop()]); });
    p1.start();
    p2.start();
    await until("both ordinary AuthMe player sessions", () => p1.ready() && p2.ready(), 45_000);
    await a.login(p1.nickname, platformPassword);
    await b.login(p2.nickname, platformPassword);
    const buyer = await b.request("/auth/session");
    const admin = new TestApi(a.base);
    await admin.login(required("TEST_ADMIN_NICKNAME"), platformPassword);
    await until("an enrolled, resupplied courier", async () => (await admin.request("/admin/couriers"))
      .some(c => c.ready && c.nickname.toLowerCase() === courier.toLowerCase()));

    const card = (await a.request("/catalog/items?query=Stone")).find(i => i.material.replace(/^minecraft:/, "") === "stone");
    assert.ok(card?.available >= 128, "Test stand must offer at least 128 warehouse stone");
    const warehouseBaseline = await stoneAt(p2, stockPoint);
    assert.ok(warehouseBaseline >= 128, "Physical warehouse STOCK must contain at least 128 eligible stone");
    const playerBaseline = await stoneAt(p1, playerPoint);
    const items = quantity => [{ itemId: card.itemId, quantity }];
    const create = (api, data) => api.request("/orders", { method: "POST", data, key: randomUUID(), status: 201 });
    const receipt = (api, id) => api.request(`/orders/${id}/receipt`, { method: "PUT", status: 204 });
    const checkDestination = async (api, id, expected) => {
      const tracking = await api.request(`/orders/${id}/tracking`);
      assert.deepEqual(tracking.deliveredContainer, expected);
    };

    const checkoutSince = Date.now();
    const purchase = await create(a, { type: "WAREHOUSE_TO_PLAYER", dropoff: playerPoint, items: items(128) });
    await pay(p1, one, banker, purchase.totalPrice, checkoutSince);
    await payload(a, purchase.orderId, "DELIVERED");
    await checkDestination(a, purchase.orderId, playerPoint);
    const frozen = await financial(a, purchase.orderId, "COLLECT", Math.round(purchase.totalPrice * 100));
    assert.deepEqual(frozen.map(p => p.kind), ["COLLECT"]);
    assert.equal(await stoneAt(p1, playerPoint), playerBaseline + 128);
    assert.equal(await stoneAt(p2, stockPoint), warehouseBaseline - 128);
    await receipt(a, purchase.orderId);
    await payload(a, purchase.orderId, "COMPLETED");
    assert.deepEqual((await financial(a, purchase.orderId, "RELEASE", Math.round(purchase.totalPrice * 100)))
      .map(p => p.kind), ["COLLECT", "RELEASE"]);

    const intake = await create(a, { type: "PLAYER_TO_WAREHOUSE", pickup: playerPoint, items: items(64) });
    assert.equal(intake.goodsPrice, 0.64);
    assert.equal(intake.totalPrice, 0);
    const trade = await financial(a, intake.orderId, "INTAKE", 64);
    assert.deepEqual(trade.map(p => p.kind), ["INTAKE"]);
    await payload(a, intake.orderId, "COMPLETED");
    const logistics = await admin.request(`/admin/orders/${intake.orderId}/logistics`);
    const unloaded = logistics.warehouse.find(work => work.kind === "INTAKE");
    assert.equal(unloaded?.state, "CONFIRMED");
    const pickupProof = logistics.courier.pickupProof;
    assert.equal(pickupProof.orderId, intake.orderId);
    assert.equal(pickupProof.courierNickname.toLowerCase(), courier.toLowerCase());
    assert.deepEqual(pickupProof.container, playerPoint);
    assert.deepEqual(pickupProof.items, [{ itemId: card.itemId, material: "stone", quantity: 64 }]);
    const authorizedAt = Date.parse(trade[0].createdAt);
    assert.ok(Date.parse(pickupProof.observedAt) <= authorizedAt && authorizedAt < Date.parse(JSON.parse(unloaded.report).unloadedAt),
      "Buyout must be authorized after verified pickup and before verified unloading");
    assert.deepEqual((await a.request(`/orders/${intake.orderId}/payment`)).map(p => p.kind), ["INTAKE"]);
    assert.equal(await stoneAt(p1, playerPoint), playerBaseline + 64);
    assert.equal(await stoneAt(p2, stockPoint), warehouseBaseline - 64);

    const offer = await create(a, { type: "PLAYER_TO_PLAYER", buyerId: buyer.userId,
      pickup: playerPoint, dropoff: stockPoint, items: items(64), sellerPrice: 0.50 });
    const acceptSince = Date.now();
    await b.request(`/orders/${offer.orderId}/offer`, { method: "PUT", data: { accept: true }, status: 204 });
    await pay(p2, two, banker, offer.totalPrice, acceptSince);
    await payload(b, offer.orderId, "DELIVERED");
    await checkDestination(b, offer.orderId, stockPoint);
    assert.deepEqual((await financial(b, offer.orderId, "COLLECT", Math.round(offer.totalPrice * 100)))
      .map(p => p.kind), ["COLLECT"]);
    assert.equal(await stoneAt(p1, playerPoint), playerBaseline);
    assert.equal(await stoneAt(p2, stockPoint), warehouseBaseline);
    await receipt(b, offer.orderId);
    await payload(b, offer.orderId, "COMPLETED");
    assert.deepEqual((await financial(a, offer.orderId, "RELEASE", 50)).map(p => p.kind), ["COLLECT", "RELEASE"]);
  });
