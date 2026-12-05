import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { randomBytes, randomUUID } from "node:crypto";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import { test } from "node:test";
import amqp from "amqplib";
import pg from "pg";
import { Broker, declareTopology, publishEvent } from "../../../../build/libs/dist/broker.js";
import { Store } from "../../../../build/libs/dist/store.js";
import { Cancelled } from "../../../../build/libs/dist/util.js";

const enabled = process.env.BOT_TEST_INTEGRATION === "1";
const task = (type, payload) => ({ messageId: randomUUID(), kind: "task", schemaVersion: 1, type, payload });

async function until(fn) {
  for (let i = 0; i < 100; i++) {
    const result = await fn();
    if (result) return result;
    await pause(100);
  }
  throw new Error("Timed out waiting for an integration observation");
}

test("durable B intake, early cancels, lease generations and confirmed event relay on real infrastructure",
  { skip: !enabled, timeout: 45_000 }, async t => {
    const suffix = randomBytes(6).toString("hex");
    const schema = `b_check_${suffix}`;
    const database = {
      host: process.env.BOT_DB_HOST ?? "localhost", port: Number(process.env.BOT_DB_PORT ?? 5432),
      database: process.env.BOT_DB_NAME ?? "mineberries_bots", user: process.env.BOT_DB_USER ?? "mineberries_bots",
      password: process.env.BOT_DB_PASSWORD ?? "change-me-bot-db",
    };
    const config = {
      connection: {
        protocol: "amqp", hostname: process.env.BOT_RABBITMQ_HOST ?? "localhost",
        port: Number(process.env.BOT_RABBITMQ_PORT ?? 5672), vhost: process.env.BOT_RABBITMQ_VHOST ?? "mineberries",
        username: process.env.BOT_RABBITMQ_USERNAME ?? "mineberries_bots",
        password: process.env.BOT_RABBITMQ_PASSWORD ?? "change-me-rabbit-bots",
      },
      tasks: `t_${suffix}`, tasksDlq: `td_${suffix}`, tasksDlx: `tx_${suffix}`,
      events: `e_${suffix}`, eventsDlq: `ed_${suffix}`, eventsDlx: `ex_${suffix}`, deliveryLimit: 20,
    };
    const admin = new pg.Client(database);
    await admin.connect();
    await admin.query(`CREATE SCHEMA ${schema}`);
    const db = { ...database, options: `-c search_path=${schema}`, connectionTimeoutMillis: 5000 };
    const key = randomBytes(32);
    const store = new Store(db, key, () => {});
    let storeOpen = true;
    const stop = new AbortController();
    let brokerRun;
    let connection, channel;
    t.after(async () => {
      stop.abort();
      await brokerRun;
      if (channel) {
        for (const queue of [config.tasks, config.events, config.tasksDlq, config.eventsDlq]) await channel.deleteQueue(queue);
        for (const exchange of [config.tasksDlx, config.eventsDlx]) await channel.deleteExchange(exchange);
      }
      await connection?.close();
      if (storeOpen) await store.close();
      await admin.query(`DROP SCHEMA ${schema} CASCADE`);
      await admin.end();
    });
    await store.open();
    const rival = new Store(db, key, () => {});
    try { await assert.rejects(rival.open(), /already running/); }
    finally { await rival.close(); }

    connection = await amqp.connect(config.connection);
    channel = await connection.createConfirmChannel();
    await declareTopology(channel, config);
    brokerRun = new Broker(config, store).run(stop.signal);
    const send = async value => {
      channel.sendToQueue(config.tasks, Buffer.from(JSON.stringify(value)), { contentType: "application/json", persistent: true });
      await channel.waitForConfirms();
    };
    const otp = task("banker.send_verification_code", { nickname: "test_player", code: "000137" });
    await send({ kind: "cancel", messageId: otp.messageId, schemaVersion: 1 });
    await send(otp);
    await send(otp);
    await send({ messageId: randomUUID(), payload: {} });
    assert.ok(await until(() => channel.get(config.tasksDlq, { noAck: true })));
    const incoming = await until(async () => (await store.pending()).find(work => work.task.messageId === otp.messageId));
    assert.equal(incoming.cancelled, true);
    assert.equal((await store.pending()).length, 1);
    const encrypted = await admin.query(`SELECT body FROM ${schema}.b_task WHERE id=$1`, [otp.messageId]);
    assert.equal(encrypted.rows[0].body.includes("000137"), false);
    assert.equal(await store.claim(otp.messageId), true);
    await assert.rejects(store.intent(otp.messageId, "otp", {}), Cancelled);
    await store.emit(otp, "CANCELED", {});
    const cancelled = await until(() => channel.get(config.events, { noAck: true }));
    assert.equal(JSON.parse(cancelled.content).type, "CANCELED");

    const inspect = task("courier.inspect_registry", {});
    await store.ingest(inspect);
    await store.claim(inspect.messageId);
    await store.emit(inspect, "ACCEPTED", { bot: "courier_test" });
    await store.emit(inspect, "COMPLETED", { observedAt: new Date().toISOString(), couriers: [] });
    const first = await until(() => channel.get(config.events, { noAck: true }));
    const second = await until(() => channel.get(config.events, { noAck: true }));
    assert.deepEqual([first, second].map(m => JSON.parse(m.content).version), [0, 1]);
    await assert.rejects(publishEvent(channel, `missing_${suffix}`, JSON.parse(second.content)), /unroutable/);

    const p = { world: "overworld", x: 1, y: 64, z: 2 };
    const reserve = task("supervisor.reserve_parcel_point", { warehouseId: 8, minimumSlots: 1 });
    await store.ingest(reserve);
    assert.equal(await store.reserve(reserve.messageId, 8, p), true);
    const load = task("supervisor.load_courier_parcel", { warehouseId: 8, parcelPoint: p, items: [] });
    await store.ingest(load);
    await store.claim(load.messageId);
    assert.equal(await store.beginLocker(reserve.messageId, load.messageId, "loading"), true);
    const manifest = [{ itemId: 1, material: "cobblestone", quantity: 1 }];
    await store.emit(load, "COMPLETED", { parcelPoint: p, loadedItems: manifest, missingItems: [], loadedAt: new Date().toISOString() },
      { locker: { id: reserve.messageId, phase: "loaded", manifest } });
    const move = task("courier.transport_parcel", { orderId: 5, pickupContainer: p, dropoffContainer: { ...p, x: 6 }, allowFallback: false });
    await store.ingest(move);
    await store.claim(move.messageId);
    await store.register("courier_test", "DummyPass");
    await store.emit(move, "ACCEPTED", { bot: "courier_test" }, { assign: "courier_test" });
    assert.equal(await store.bindLocker(reserve.messageId, move.messageId, 5, "pickup", null), true);
    assert.equal(await store.release(reserve.messageId), false);
    await store.checkpoint(move.messageId, { phase: "stowed" });
    const action = await store.intent(move.messageId, "stowing", { point: p });
    await store.observe(action, { verified: true });
    assert.equal((await store.couriers())[0].assigned, true);
    assert.equal(await store.beginCollection("buyer_test", otp.messageId), true);
    await store.unmatched("buyer_test", 1, new Date().toISOString());
    assert.equal(await store.beginCollection("buyer_test", move.messageId), false);

    stop.abort();
    await brokerRun;
    await store.close();
    storeOpen = false;
    const restarted = new Store(db, key, () => {});
    try {
      await restarted.open();
      const recovered = (await restarted.pending()).find(work => work.task.messageId === move.messageId);
      assert.equal(recovered.bot, "courier_test");
      assert.deepEqual(recovered.checkpoint, { phase: "stowed" });
      assert.deepEqual((await restarted.actionEvidence(move.messageId, "stowing")).evidence, { verified: true });
      assert.equal(await restarted.courierPassword("courier_test"), "DummyPass");
      await restarted.claim(move.messageId);
      await restarted.emit(move, "COMPLETED", {
        orderId: 5, courierNickname: "courier_test", disposition: "DELIVERED", reason: "NONE",
        container: move.payload.dropoffContainer, usedFallback: false, pickedUpItems: manifest, locatedItems: manifest,
        finishedAt: new Date().toISOString(),
      }, { disposition: "DELIVERED" });
      assert.equal(await restarted.release(reserve.messageId), true);
      const next = task("supervisor.reserve_parcel_point", { warehouseId: 8, minimumSlots: 1 });
      await restarted.ingest(next);
      assert.equal(await restarted.reserve(next.messageId, 8, p), false);
      assert.equal((await restarted.leaseAt(p)).phase, "released");

      const spare = { ...p, x: 9 };
      const allocation = () => ({ ...task("supervisor.reserve_parcel_point",
        { warehouseId: 8, minimumSlots: 1, reusable: true }), schemaVersion: 2 });
      const old = allocation(), reuse = allocation();
      for (const work of [old, reuse]) await restarted.ingest(work);
      assert.equal(await restarted.reserve(old.messageId, 8, spare, true), true);
      assert.equal(await restarted.reserve(reuse.messageId, 8, spare, true), false);
      assert.equal(await restarted.release(old.messageId), true);
      assert.equal(await restarted.reserve(reuse.messageId, 8, spare, true), true);
      assert.equal(await restarted.beginLocker(old.messageId, load.messageId, "loading"), false);
      assert.equal((await restarted.leaseAt(spare)).id, reuse.messageId);

      const buyer = task("banker.collect_payment", { payerNickname: "retry_payer", amount: 1, timeoutSeconds: 900 });
      assert.equal(await restarted.beginCollection("retry_payer", buyer.messageId), true);
      assert.equal(await restarted.beginCollection("retry_payer", buyer.messageId), true);
      await restarted.endCollection("retry_payer", buyer.messageId);
      assert.equal(await restarted.beginCollection("retry_payer", move.messageId), true);

      const p2w = { ...task("courier.transport_parcel", { orderId: 17, pickupContainer: p, dropoffContainer: spare, allowFallback: false,
        delivery: { items: manifest, pickupAllocationId: null, dropoffAllocationId: reuse.messageId, purchaseAtPickup: true } }), schemaVersion: 2 };
      await restarted.ingest(p2w);
      await restarted.claim(p2w.messageId);
      await restarted.emit(p2w, "ACCEPTED", { bot: "courier_test" }, { assign: "courier_test" });
      const intent = await restarted.intent(p2w.messageId, "taking", { point: p });
      const pickup = { orderId: 17, courierNickname: "courier_test", container: p, items: manifest, observedAt: new Date().toISOString() };
      await restarted.observe(intent, { verified: true }, { taskId: p2w.messageId, checkpoint: { phase: "held", pickup },
        progress: { type: p2w.type, payload: { stage: "PICKUP2", pickup } } });
      const outbox = (await restarted.unsent()).filter(e => e.messageId === p2w.messageId);
      assert.deepEqual(outbox.map(e => e.version), [0, 1]);
      assert.deepEqual(outbox[1].payload.pickup, pickup);
    } finally { await restarted.close(); }

    const settingsDir = await mkdtemp(join(tmpdir(), "mineberries-b-"));
    const filename = join(settingsDir, "settings.json");
    await writeFile(filename, JSON.stringify({
      server: { host: "127.0.0.1", port: 1, worlds: { overworld: "minecraft:overworld" } },
      banker: { nickname: "banker_test", passwordEnv: "BOT_TEST_BANKER_PASSWORD" },
      supervisor: { nickname: "store_test", passwordEnv: "BOT_TEST_SUPERVISOR_PASSWORD" },
      warehouses: [], catalog: [],
    }));
    const instance = spawn(process.execPath, ["build/libs/dist/main.js"], {
      env: {
        ...process.env, DEBUG: "", DEBUG_MINECRAFT_PROTOCOL: "",
        PGOPTIONS: db.options, BOT_CONFIG_FILE: filename, BOT_STORAGE_KEY: key.toString("base64"),
        BOT_MC_HOST: "127.0.0.1", BOT_MC_PORT: "1",
        BOT_BANKER_NICKNAME: "banker_test", BOT_SUPERVISOR_NICKNAME: "store_test",
        BOT_BANKER_AUTHME_REGISTER: "false", BOT_SUPERVISOR_AUTHME_REGISTER: "false",
        BOT_DB_HOST: database.host, BOT_DB_PORT: String(database.port), BOT_DB_NAME: database.database,
        BOT_DB_USER: database.user, BOT_DB_PASSWORD: database.password, BOT_DB_TLS: "false",
        BOT_RABBITMQ_HOST: config.connection.hostname, BOT_RABBITMQ_PORT: String(config.connection.port),
        BOT_RABBITMQ_USERNAME: config.connection.username, BOT_RABBITMQ_PASSWORD: config.connection.password,
        BOT_RABBITMQ_VHOST: config.connection.vhost, BOT_RABBITMQ_TLS: "false",
        BOT_TASKS_QUEUE: config.tasks, BOT_EVENTS_QUEUE: config.events,
        BOT_TASKS_DLX: config.tasksDlx, BOT_TASKS_DLQ: config.tasksDlq,
        BOT_EVENTS_DLX: config.eventsDlx, BOT_EVENTS_DLQ: config.eventsDlq,
        BOT_TEST_BANKER_PASSWORD: "DummyBankPass", BOT_TEST_SUPERVISOR_PASSWORD: "DummyStorePass",
      },
      stdio: "ignore",
    });
    const exit = new Promise(resolve => instance.once("exit", resolve));
    try {
      const registry = task("courier.inspect_registry", {});
      await send(registry);
      const observed = await until(async () => {
        const message = await channel.get(config.events, { noAck: true });
        const event = message && JSON.parse(message.content);
        return event?.messageId === registry.messageId && event.type === "COMPLETED" ? event : undefined;
      });
      assert.deepEqual(observed.payload.couriers, [{ nickname: "courier_test", position: null, state: "OFFLINE" }]);
    } finally {
      instance.kill();
      try {
        assert.equal(await Promise.race([exit, pause(6000, "timeout", { ref: false })]), 0);
      } finally {
        if (instance.exitCode === null && instance.signalCode === null) instance.kill("SIGKILL");
        await rm(settingsDir, { recursive: true, force: true });
      }
    }
  });
