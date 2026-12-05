import { createPrivateKey, type KeyObject } from "node:crypto";
import { readFileSync } from "node:fs";
import { z } from "zod";
import { nicknamePattern, normalizedMaterial, pointKey, type Point } from "./wire.js";

const name = z.string().regex(nicknamePattern);
const world = z.string().min(1).max(50).regex(/^[A-Za-z0-9_:.\/-]+$/);
const material = z.string().regex(/^(?:minecraft:)?[a-z0-9_]+$/).transform(normalizedMaterial);
const id = z.number().int().positive();
const point = z.strictObject({
  world, x: z.number().int().min(-29999999).max(29999999),
  y: z.number().int().min(-64).max(319), z: z.number().int().min(-29999999).max(29999999),
});
const bounds = z.strictObject({ from: point, to: point });
const ender = z.strictObject({ fixed: z.array(point).max(16).default([]), pads: z.array(point).max(16).default([]) });
const emptyEnder = () => ({ fixed: [], pads: [] });
const botAccount = z.strictObject({ nickname: name, passwordEnv: z.string().regex(/^[A-Z][A-Z0-9_]*$/) });
const settingsSchema = z.strictObject({
  server: z.strictObject({
    host: z.string().min(1).max(253),
    port: z.number().int().min(1).max(65535).default(25565),
    worlds: z.record(world, world),
  }),
  banker: botAccount,
  supervisor: botAccount,
  warehouses: z.array(z.strictObject({
    warehouseId: id, bounds, entrance: point, lockers: bounds, ender: ender.default(emptyEnder),
  })).max(32),
  // Retained only for recovery of legacy v1 jobs. Version 2 takes endpoints from the order.
  handoffs: z.array(z.strictObject({
    orderId: id, direction: z.enum(["pickup", "dropoff"]), point,
    fallback: z.array(point).max(8).default([]), ender: ender.default(emptyEnder),
    intake: z.array(z.strictObject({ itemId: id, material, quantity: z.number().int().min(1).max(2_147_483_647) })).min(1).max(100).optional(),
  })).max(4096).default([]),
  catalog: z.array(z.strictObject({ itemId: id, material })).max(10_000).default([]),
  gear: z.strictObject({
    enderChests: z.number().int().min(1).max(2).default(1),
    pickaxeUses: z.number().int().min(4).max(64).default(8),
    food: material.default("cooked_beef"),
    minFood: z.number().int().min(0).max(64).default(8),
  }).prefault({}),
  courierLimit: z.number().int().min(1).max(200).default(16),
  trustLivePaymentTimestamps: z.boolean().default(false),
  courierKeys: z.record(z.string().regex(/^[A-Za-z0-9_.-]{1,64}$/), z.string().min(1)).default({}),
});

export type Settings = z.infer<typeof settingsSchema>;
export type WarehouseConfig = Settings["warehouses"][number];
export type EnderAccess = z.infer<typeof ender>;
export type Bounds = z.infer<typeof bounds>;
export type Account = { nickname: string; password: string };

export function inBounds(p: Point, { from, to }: Bounds): boolean {
  return p.world === from.world && p.x >= from.x && p.x <= to.x && p.y >= from.y && p.y <= to.y &&
    p.z >= from.z && p.z <= to.z;
}

export function within(a: Point, b: Point, range: number): boolean {
  return a.world === b.world && Math.max(Math.abs(a.x - b.x), Math.abs(a.y - b.y), Math.abs(a.z - b.z)) <= range;
}

function overlap(a: Bounds, b: Bounds): boolean {
  return a.from.world === b.from.world && a.from.x <= b.to.x && b.from.x <= a.to.x &&
    a.from.y <= b.to.y && b.from.y <= a.to.y && a.from.z <= b.to.z && b.from.z <= a.to.z;
}

export function parseSettings(input: unknown): Settings {
  const parsed = settingsSchema.safeParse(input);
  if (!parsed.success) throw new Error(`Invalid BOT_CONFIG_FILE field: ${parsed.error.issues[0]?.path.join(".") || "root"}`);
  const cfg = parsed.data;
  const requireWorld = (p: Point) => {
    if (!Object.hasOwn(cfg.server.worlds, p.world)) throw new Error("A configured point has no server world mapping");
  };
  const ids = new Set<number>();
  const materialNames = new Set<string>();
  for (const entry of cfg.catalog) {
    if (ids.has(entry.itemId) || materialNames.has(entry.material)) throw new Error("Duplicate catalog material or ID");
    ids.add(entry.itemId);
    materialNames.add(entry.material);
  }
  const validArea = (area: Bounds) => {
    requireWorld(area.from);
    if (!inBounds(area.from, area) || area.to.world !== area.from.world ||
        (area.to.x - area.from.x + 1) * (area.to.y - area.from.y + 1) * (area.to.z - area.from.z + 1) > 500_000) {
      throw new Error("Invalid or oversized warehouse bounds");
    }
  };
  const warehouseIds = new Set<number>();
  const checkEnder = (access: EnderAccess, worldName: string) => {
    for (const p of [...access.fixed, ...access.pads]) {
      requireWorld(p);
      if (p.world !== worldName) throw new Error("Ender fixture must be in the endpoint world");
    }
  };
  for (const site of cfg.warehouses) {
    validArea(site.bounds);
    validArea(site.lockers);
    if (warehouseIds.has(site.warehouseId) || ![site.entrance, site.lockers.from, site.lockers.to]
      .every(p => inBounds(p, site.bounds))) throw new Error("Invalid warehouse footprint or duplicate warehouse ID");
    warehouseIds.add(site.warehouseId);
    checkEnder(site.ender, site.bounds.from.world);
    if (cfg.warehouses.some(other => other !== site && overlap(other.bounds, site.bounds))) {
      throw new Error("Warehouse areas may not overlap");
    }
  }
  const handoffPoints = new Set<string>();
  for (const handoff of cfg.handoffs) {
    checkEnder(handoff.ender, handoff.point.world);
    if (handoff.fallback.length && handoff.direction !== "dropoff") throw new Error("Only a drop-off can have fallbacks");
    if (handoff.intake && handoff.direction !== "pickup") throw new Error("Intake approval belongs to a player pickup");
    for (const p of [handoff.point, ...handoff.fallback]) {
      requireWorld(p);
      if (!within(p, handoff.point, 8) || handoffPoints.has(pointKey(p)) || cfg.warehouses.some(s => inBounds(p, s.bounds))) {
        throw new Error("Handoff locations must be unique, outside warehouses, and in fallback range");
      }
      handoffPoints.add(pointKey(p));
    }
  }
  if (new Set(Object.values(cfg.server.worlds)).size !== Object.keys(cfg.server.worlds).length ||
      !Object.keys(cfg.server.worlds).length) throw new Error("Server world mappings must be unique and nonempty");
  if (cfg.banker.nickname.toLowerCase() === cfg.supervisor.nickname.toLowerCase()) {
    throw new Error("Banker and supervisor must use different accounts");
  }
  const fixtures = [...cfg.warehouses.map(s => s.ender), ...cfg.handoffs.map(e => e.ender)];
  const fixed = new Set(fixtures.flatMap(e => e.fixed.map(pointKey)));
  for (const p of fixtures.flatMap(e => [...e.fixed, ...e.pads])) {
    if (handoffPoints.has(pointKey(p)) || cfg.warehouses.some(s => inBounds(p, s.lockers))) {
      throw new Error("An Ender fixture overlaps a parcel locker");
    }
  }
  if (fixtures.some(e => e.pads.some(p => fixed.has(pointKey(p))))) {
    throw new Error("An Ender pad also names a permanent Ender Chest");
  }
  return cfg;
}

function env(name: string): string {
  const value = process.env[name];
  if (!value) throw new Error(`Missing ${name}`);
  return value;
}

function port(variable: string, fallback: number, max = 65535): number {
  const value = process.env[variable] ?? String(fallback);
  if (!/^\d+$/.test(value) || Number(value) < 1 || Number(value) > max) throw new Error(`Invalid ${variable}`);
  return Number(value);
}

export function validPassword(password: string): boolean {
  return /^\S{1,128}$/u.test(password) && !/[\u0000-\u001f\u007f§]/.test(password) && Buffer.byteLength(password) <= 128;
}

function account(input: z.infer<typeof botAccount>, registerEnv: string): Account & { registerOnFirstJoin: boolean } {
  const password = env(input.passwordEnv);
  if (!validPassword(password)) throw new Error("Invalid AuthMe password setting");
  const register = process.env[registerEnv] ?? "true";
  if (register !== "true" && register !== "false") throw new Error(`Invalid ${registerEnv}; expected true or false`);
  return { nickname: input.nickname, password, registerOnFirstJoin: register === "true" };
}

export function loadConfig() {
  if (process.env.DEBUG || process.env.DEBUG_MINECRAFT_PROTOCOL) {
    throw new Error("Unset protocol debug flags before running a service with credentials");
  }
  let raw: unknown;
  try { raw = JSON.parse(readFileSync(env("BOT_CONFIG_FILE"), "utf8")); }
  catch { throw new Error("Cannot read BOT_CONFIG_FILE as JSON"); }
  const base = parseSettings(raw);
  const settings = parseSettings({ ...base, server: { ...base.server, host: process.env.BOT_MC_HOST ?? base.server.host,
    port: port("BOT_MC_PORT", base.server.port) },
    banker: { ...base.banker, nickname: process.env.BOT_BANKER_NICKNAME ?? base.banker.nickname },
    supervisor: { ...base.supervisor, nickname: process.env.BOT_SUPERVISOR_NICKNAME ?? base.supervisor.nickname } });
  const storageKey = Buffer.from(env("BOT_STORAGE_KEY"), "base64");
  if (storageKey.length !== 32) throw new Error("BOT_STORAGE_KEY must encode 32 bytes");
  const keys = new Map<string, KeyObject>();
  for (const [keyId, path] of Object.entries(settings.courierKeys)) {
    try {
      const key = createPrivateKey(readFileSync(path));
      if (key.asymmetricKeyType !== "rsa" || (key.asymmetricKeyDetails?.modulusLength ?? 0) < 2048) throw new Error();
      keys.set(keyId, key);
    } catch { throw new Error("Cannot load a configured courier RSA private key"); }
  }
  return {
    settings, storageKey, keys, banker: account(settings.banker, "BOT_BANKER_AUTHME_REGISTER"),
    supervisor: account(settings.supervisor, "BOT_SUPERVISOR_AUTHME_REGISTER"),
    health: { host: process.env.BOT_HEALTH_HOST ?? "127.0.0.1", port: port("BOT_HEALTH_PORT", 8091) },
    database: {
      host: process.env.BOT_DB_HOST ?? "localhost", port: port("BOT_DB_PORT", 5432),
      database: env("BOT_DB_NAME"), user: env("BOT_DB_USER"), password: env("BOT_DB_PASSWORD"),
      connectionTimeoutMillis: 5000, statement_timeout: 8000,
      ssl: process.env.BOT_DB_TLS === "true",
    },
    broker: {
      connection: {
        protocol: process.env.BOT_RABBITMQ_TLS === "true" ? "amqps" : "amqp",
        hostname: process.env.BOT_RABBITMQ_HOST ?? "localhost", port: port("BOT_RABBITMQ_PORT", 5672),
        username: env("BOT_RABBITMQ_USERNAME"), password: env("BOT_RABBITMQ_PASSWORD"),
        vhost: env("BOT_RABBITMQ_VHOST"), heartbeat: 15,
      },
      tasks: process.env.BOT_TASKS_QUEUE ?? "tasks", events: process.env.BOT_EVENTS_QUEUE ?? "events",
      tasksDlq: process.env.BOT_TASKS_DLQ ?? "tasks.dlq", eventsDlq: process.env.BOT_EVENTS_DLQ ?? "events.dlq",
      tasksDlx: process.env.BOT_TASKS_DLX ?? "tasks.dlx", eventsDlx: process.env.BOT_EVENTS_DLX ?? "events.dlx",
      deliveryLimit: port("BOT_RABBITMQ_DELIVERY_LIMIT", 20, 100_000),
    },
  };
}

export type Config = ReturnType<typeof loadConfig>;
