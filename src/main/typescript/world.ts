import type { Bot } from "mineflayer";
import pathfinderPackage from "mineflayer-pathfinder";
import type { Block } from "prismarine-block";
import type { Window } from "prismarine-windows";
import { Vec3 } from "vec3";
import { pathfinder, Session } from "./bot.js";
import { inBounds, type Bounds, type WarehouseConfig } from "./config.js";
import { describe, digest, equalCounts, fits, subtract, type Count, type Stack, type Inventory } from "./items.js";
import { bounded, Disconnected, Refusal } from "./util.js";
import { pointKey, samePoint, type Point } from "./wire.js";

export type Role = "STOCK" | "RESUPPLY" | "QUARANTINE";
export interface ChestRef { point: Point; size: 27 | 54; kind: "chest" | "ender_chest"; other?: Point }
export type SignedChest = { chest: ChestRef; role: Role };
export interface Snapshot { chest: Inventory; player: Inventory }
export interface MoveJournal {
  before(snapshot: Snapshot): Promise<string>;
  verified(id: string, snapshot: Snapshot): Promise<void>;
  guard?: () => void;
}

const vec = (p: Point) => new Vec3(p.x, p.y, p.z);
const horizontal = {
  north: new Vec3(0, 0, -1), east: new Vec3(1, 0, 0), south: new Vec3(0, 0, 1), west: new Vec3(-1, 0, 0),
};
const faces = [new Vec3(0, -1, 0), new Vec3(0, 1, 0), horizontal.north, horizontal.south, horizontal.west, horizontal.east];
const offset = (p: Point, v: Vec3): Point => ({ ...p, x: p.x + v.x, y: p.y + v.y, z: p.z + v.z });
const cardinal = (name: unknown): Vec3 | undefined => typeof name === "string" && Object.hasOwn(horizontal, name)
  ? horizontal[name as keyof typeof horizontal] : undefined;
type RayHit = Block & { face: number; intersect: Vec3 };
type Move = Parameters<pathfinderPackage.goals.Goal["isEnd"]>[0];

const eyeHeight = (bot: Bot) => (bot.entity as { eyeHeight?: number }).eyeHeight ?? 1.62;

function hitBlock(bot: Bot, pos: Vec3, eye: Vec3): RayHit | undefined {
  const direction = pos.offset(0.5, 0.5, 0.5).minus(eye);
  if (direction.norm() > 4 || !direction.norm()) return;
  const hit = bot.world.raycast(eye, direction.normalize(), 4) as RayHit | null;
  if (hit?.position.equals(pos) && faces[hit.face]) return hit;
}

/** Use the same ray to plan and to interact; chest shapes are not full cubes. */
class InteractionGoal extends pathfinderPackage.goals.Goal {
  constructor(private readonly bot: Bot, private readonly block: Vec3) { super(); }
  heuristic(node: Move): number {
    return Math.max(0, Math.hypot(node.x - this.block.x, node.y - this.block.y, node.z - this.block.z) - 3);
  }
  isEnd(node: Move): boolean {
    return !!hitBlock(this.bot, this.block, new Vec3(node.x + 0.5, node.y + eyeHeight(this.bot), node.z + 0.5));
  }
}

export function signRole(text: string): Role | undefined {
  const lines = text.trimEnd().split("\n");
  if (lines.length !== 2 || lines[0] !== "[Mineberries]") return;
  const role = lines[1];
  if (role === "STOCK" || role === "RESUPPLY" || role === "QUARANTINE") return role;
}

export function chestTitle(title: unknown): string | undefined {
  if (typeof title === "string") {
    try { return chestTitle(JSON.parse(title)); } catch { return; }
  }
  if (!title || typeof title !== "object") return;
  if ("translate" in title && typeof title.translate === "string") return title.translate;
  const value = (title as { value?: { translate?: { value?: unknown } } }).value?.translate?.value;
  return typeof value === "string" ? value : undefined;
}

export class World {
  private readonly deniedWindows = new Map<string, number>();

  constructor(readonly session: Session) {}

  position(): Point | null {
    if (!this.session.ready()) return null;
    const { x, y, z } = this.session.player().entity.position;
    const world = this.session.world();
    return world && [x, y, z].every(Number.isFinite) ? { world, x, y, z } : null;
  }

  private player(point: Point): Bot {
    const bot = this.session.player();
    if (this.session.world() !== point.world) throw new Refusal("Endpoint is not in the courier's current supported world");
    return bot;
  }

  block(point: Point, extra = false): Block | null {
    return this.player(point).blockAt(vec(point), extra);
  }

  async go(point: Point, goal: "near" | "block" | "chunk" = "near"): Promise<void> {
    const bot = this.player(point);
    const route = pathfinder(bot);
    const target = goal === "block" ? new InteractionGoal(bot, vec(point))
      : goal === "chunk" ? new pathfinderPackage.goals.GoalNearXZ(point.x, point.z, 3)
        : new pathfinderPackage.goals.GoalNear(point.x, point.y, point.z, 2);
    try {
      if (goal === "near") {
        let position = bot.entity.position;
        let distance = Math.hypot(point.x - position.x, point.z - position.z);
        while (distance > 40) {
          const x = Math.floor(position.x + 22 * (point.x - position.x) / distance);
          const z = Math.floor(position.z + 22 * (point.z - position.z) / distance);
          await bounded(route.goto(new pathfinderPackage.goals.GoalNearXZ(x, z, 3)), 45_000,
            () => new Refusal("No safe walking route to the next area", true));
          if (this.player(point) !== bot) throw new Disconnected();
          position = bot.entity.position;
          const remaining = Math.hypot(point.x - position.x, point.z - position.z);
          if (remaining > distance - 5) throw new Refusal("Courier could not make progress toward the endpoint", true);
          distance = remaining;
        }
      }
      await bounded(route.goto(target), goal === "near" ? 90_000 : 45_000, () => new Refusal("Minecraft endpoint could not be reached", true));
    } catch (error) {
      if (error instanceof Disconnected) throw error;
      this.player(point);
      throw new Refusal("Minecraft endpoint could not be reached", true);
    } finally {
      route.setGoal(null);
    }
  }

  async arrive(point: Point): Promise<void> {
    // Don't ask GoalLookAtBlock to raycast an unloaded block in a remote chunk.
    if (!this.block(point)) await this.go(point);
    if (!this.block(point)) throw new Refusal("Endpoint chunk did not load", true);
  }

  chest(point: Point): ChestRef | undefined {
    const block = this.block(point);
    if (block?.name !== "chest") return;
    const { type, facing } = block.getProperties();
    if (type === "single") return { point, size: 27, kind: "chest" };
    const front = cardinal(facing);
    if (!front || (type !== "left" && type !== "right")) return;
    const other = offset(point, type === "left" ? new Vec3(-front.z, 0, front.x) : new Vec3(front.z, 0, -front.x));
    const partner = this.block(other);
    const props = partner?.getProperties();
    if (partner?.name !== "chest" || props?.facing !== facing || props?.type !== (type === "left" ? "right" : "left")) return;
    return type === "left" ? { point, size: 54, kind: "chest", other } : { point: other, size: 54, kind: "chest", other: point };
  }

  async locker(point: Point): Promise<ChestRef> {
    await this.arrive(point);
    const chest = this.chest(point);
    if (!chest || chest.size !== 27) throw new Refusal("Approved parcel endpoint is not a single ordinary chest");
    return chest;
  }

  async ender(point: Point): Promise<ChestRef> {
    await this.arrive(point);
    if (this.block(point)?.name !== "ender_chest") throw new Refusal("Ender Chest fixture is not present");
    return { point, size: 27, kind: "ender_chest" };
  }

  /** An ordinary client can use nearby fixed access or try a temporary placement in empty space. */
  nearbyEnder(point: Point): { fixed: Point[]; pads: Point[] } {
    const fixed: Point[] = [], pads: Point[] = [];
    for (let distance = 1; distance <= 4; distance++) {
      for (let dx = -distance; dx <= distance; dx++) for (let dz = -distance; dz <= distance; dz++) {
        if (Math.abs(dx) + Math.abs(dz) !== distance) continue;
        for (const dy of [0, 1, -1]) {
          const here = { ...point, x: point.x + dx, y: point.y + dy, z: point.z + dz };
          const block = this.block(here);
          if (block?.name === "ender_chest") fixed.push(here);
          if (block?.name !== "air" || this.block({ ...here, y: here.y + 1 })?.name !== "air") continue;
          const floor = this.block({ ...here, y: here.y - 1 });
          if (floor?.boundingBox === "block" && !/(chest|barrel|furnace|table|hopper|shulker)/.test(floor.name)) pads.push(here);
        }
      }
    }
    return { fixed: fixed.slice(0, 8), pads: pads.slice(0, 8) };
  }

  stockRole(site: WarehouseConfig, ref: ChestRef): Role | undefined {
    const blocks = ref.other ? [ref.point, ref.other] : [ref.point];
    if (blocks.some(p => !inBounds(p, site.bounds))) return;
    const labels = this.labels(ref);
    return labels?.length === 1 ? signRole(labels[0]!) : undefined;
  }

  isLocker(site: WarehouseConfig, ref: ChestRef): boolean {
    return ref.size === 27 && inBounds(ref.point, site.lockers) && this.labels(ref)?.length === 0;
  }

  private labels(ref: ChestRef): string[] | undefined {
    const blocks = ref.other ? [ref.point, ref.other] : [ref.point];
    const labels: string[] = [];
    for (const chest of blocks) {
      for (const direction of Object.values(horizontal)) {
        const p = offset(chest, direction);
        // At a footprint edge a sign can face outward, but it must still be mounted on this chest.
        const sign = this.block(p, true);
        if (!sign) return;
        if (!sign.name.endsWith("_wall_sign") || !cardinal(sign.getProperties().facing)?.equals(direction)) continue;
        if (!(sign as Block & { entity?: unknown }).entity) return;
        const front = sign.getSignText()[0];
        if (front.split("\n")[0] === "[Mineberries]") labels.push(front);
      }
    }
    return labels;
  }

  async discover(site: WarehouseConfig, complete: boolean): Promise<{ chests: SignedChest[]; lockers: ChestRef[] }> {
    if (complete) {
      await this.go(site.entrance);
      await this.session.ticks(this.player(site.entrance), 3);
    }
    const seen = new Map<string, ChestRef>();
    const { from, to } = site.bounds;
    const bot = this.player(from);
    for (let cx = from.x >> 4; cx <= to.x >> 4; cx++) {
      for (let cz = from.z >> 4; cz <= to.z >> 4; cz++) {
        if (!bot.world.getColumn(cx, cz)) {
          if (!complete) continue;
          await this.go({ ...site.entrance, x: cx * 16 + 8, z: cz * 16 + 8 }, "chunk");
          await this.session.ticks(bot, 5);
          if (!bot.world.getColumn(cx, cz)) throw new Refusal("Warehouse scan could not cover every configured chunk", true);
        }
        for (const p of this.positions(site.bounds, cx, cz)) {
          const block = this.block(p);
          if (!block && complete) throw new Refusal("Warehouse chunk went missing during scan", true);
          if (block?.name !== "chest") continue;
          const ref = this.chest(p);
          if (!ref && complete) throw new Refusal("Cannot validate both halves of a warehouse chest", true);
          if (ref) seen.set(pointKey(ref.point), ref);
        }
      }
    }
    const chests: SignedChest[] = [];
    const lockers: ChestRef[] = [];
    for (const ref of seen.values()) {
      // A sweep can extend beyond one view. Reload the chest and its sign before interpreting it.
      if (complete) await this.arrive(ref.point);
      const current = this.chest(ref.point);
      if (!current || current.size !== ref.size || !samePoint(ref.point, current.point) ||
          (ref.other && (!current.other || !samePoint(ref.other, current.other)))) {
        if (complete) throw new Refusal("Warehouse chest changed during discovery", true);
        continue;
      }
      const role = this.stockRole(site, current);
      if (role) chests.push({ chest: current, role });
      else if (this.isLocker(site, current)) lockers.push(current);
      else if (complete && this.labels(current)?.length !== 0) {
        throw new Refusal("Warehouse chest has ambiguous, invalid, or unreadable labels", true);
      }
    }
    return { chests, lockers };
  }

  private *positions(area: Bounds, cx: number, cz: number): Iterable<Point> {
    for (let x = Math.max(cx * 16, area.from.x); x <= Math.min(cx * 16 + 15, area.to.x); x++) {
      for (let z = Math.max(cz * 16, area.from.z); z <= Math.min(cz * 16 + 15, area.to.z); z++) {
        for (let y = area.from.y; y <= area.to.y; y++) yield { world: area.from.world, x, y, z };
      }
    }
  }

  private describe(bot: Bot, window: Window, from: number, to: number): Inventory {
    const silk = bot.registry.enchantmentsByName.silk_touch?.id;
    const stacks: Stack[] = [];
    for (let slot = from; slot < to; slot++) {
      const item = window.slots[slot];
      if (item) stacks.push(describe(item, silk, slot));
    }
    return { slots: to - from, stacks };
  }

  inventory(): Inventory {
    const bot = this.session.player();
    if (bot.currentWindow || bot.inventory.selectedItem) throw new Refusal("Player inventory has an outstanding window or cursor");
    return this.describe(bot, bot.inventory, bot.inventory.inventoryStart, bot.inventory.inventoryEnd);
  }

  private assertRef(ref: ChestRef): void {
    if (ref.kind === "ender_chest") {
      if (this.block(ref.point)?.name !== "ender_chest") throw new Refusal("Ender Chest changed before interaction");
      return;
    }
    const current = this.chest(ref.point);
    if (!current || current.size !== ref.size || !samePoint(current.point, ref.point) ||
        (ref.other && (!current.other || !samePoint(ref.other, current.other)))) {
      throw new Refusal("Chest layout changed before interaction");
    }
  }

  private async window<T>(ref: ChestRef, work: (bot: Bot, window: Window) => Promise<T>): Promise<T> {
    await this.arrive(ref.point);
    const key = pointKey(ref.point);
    const denied = this.deniedWindows.get(key);
    if (denied && denied > Date.now()) throw new Refusal("Chest access was blocked", true);
    this.deniedWindows.delete(key);
    this.assertRef(ref);
    let bot = this.player(ref.point);
    const pos = vec(ref.point);
    if (!hitBlock(bot, pos, bot.entity.position.offset(0, eyeHeight(bot), 0))) {
      await this.go(ref.point, "block");
      bot = this.player(ref.point);
    }
    if (bot.currentWindow || bot.inventory.selectedItem) throw new Refusal("Another Minecraft window or cursor is active");
    const block = this.block(ref.point);
    this.assertRef(ref);
    const center = pos.offset(0.5, 0.5, 0.5);
    const hit = hitBlock(bot, pos, bot.entity.position.offset(0, eyeHeight(bot), 0));
    const face = hit && faces[hit.face];
    if (!block || !hit?.position.equals(pos) || !face) throw new Refusal("No usable line of sight to the chest", true);
    await bot.lookAt(center, true);
    let window: Window;
    try {
      window = await bounded(bot.openBlock(block, face, hit.intersect.minus(pos)), 21_000,
        () => new Refusal("No inventory window arrived"));
    } catch {
      this.player(ref.point);
      // A late window cannot be attributed to a different right-click on this connection.
      // Reconnect before continuing and briefly remember this blocked fixture.
      this.deniedWindows.set(key, Date.now() + 120_000);
      this.session.reset();
      throw new Disconnected();
    }
    try {
      const expected = ref.kind === "ender_chest" ? "container.enderchest" : ref.size === 54 ? "container.chestDouble" : "container.chest";
      if (window.type !== `minecraft:generic_9x${ref.size / 9}` || window.inventoryStart !== ref.size ||
          chestTitle(window.title) !== expected || window.selectedItem) {
        throw new Refusal("Window is not the expected vanilla chest");
      }
      this.assertRef(ref);
      return await work(bot, window);
    } finally {
      if (bot.currentWindow === window) bot.closeWindow(window);
    }
  }

  private snapshot(bot: Bot, window: Window): Snapshot {
    return {
      chest: this.describe(bot, window, 0, window.inventoryStart),
      player: this.describe(bot, window, window.inventoryStart, window.inventoryEnd),
    };
  }

  async read(ref: ChestRef, guard?: () => void): Promise<Snapshot> {
    return this.window(ref, async (bot, window) => {
      guard?.();
      return this.snapshot(bot, window);
    });
  }

  async move(ref: ChestRef, direction: "take" | "put", amounts: readonly Count[], journal: MoveJournal): Promise<Snapshot> {
    let expected!: { chest: Count[]; player: Count[] };
    let id!: string;
    await this.window(ref, async (bot, window) => {
      journal.guard?.();
      const before = this.snapshot(bot, window);
      const source = direction === "take" ? before.chest : before.player;
      const target = direction === "take" ? before.player : before.chest;
      const moved = digest(amounts);
      const remaining = subtract(source.stacks, moved);
      if (!fits(target, moved)) throw new Refusal("Inventory does not have room for the verified transfer");
      const combined = digest([...target.stacks, ...moved]);
      expected = direction === "take" ? { chest: remaining, player: combined } : { chest: combined, player: remaining };
      id = await journal.before(before);
      this.assertRef(ref);
      journal.guard?.();
      const [first, last] = direction === "take" ? [window.inventoryStart, window.inventoryEnd] : [0, window.inventoryStart];
      await this.click(bot, window, moved, source.stacks, first, last);
      await this.session.ticks(bot, 4);
    });
    // Do not use Mineflayer's local click prediction as proof. Reopen and compare both inventories.
    const fresh = await this.read(ref, journal.guard);
    if (!equalCounts(fresh.chest.stacks, expected.chest) || !equalCounts(fresh.player.stacks, expected.player)) {
      throw new Refusal("The server did not confirm the complete inventory move");
    }
    await journal.verified(id, fresh);
    return fresh;
  }

  private async click(bot: Bot, window: Window, items: Count[], source: Stack[], first: number, last: number): Promise<void> {
    const silk = bot.registry.enchantmentsByName.silk_touch?.id;
    const click = async (slot: number, button: number) => {
      if (this.session.player() !== bot || bot.currentWindow !== window) throw new Disconnected();
      try { await bounded(bot.clickWindow(slot, button, 0), 2500, () => new Disconnected()); }
      catch (error) {
        if (error instanceof Disconnected) this.session.reset();
        throw error;
      }
    };
    for (const item of items) {
      let remaining = item.count;
      for (const stack of source.filter(s => s.key === item.key)) {
        if (remaining === 0) break;
        const current = window.slots[stack.slot];
        if (!current || describe(current, silk).key !== item.key || current.count !== stack.count || window.selectedItem) {
          throw new Refusal("Source stack or cursor changed during transfer");
        }
        await click(stack.slot, 0);
        const slots = Array.from({ length: last - first }, (_, i) => first + i);
        slots.sort((a, b) => Number(!window.slots[a]) - Number(!window.slots[b]));
        const held = () => window.selectedItem;
        for (const slot of slots) {
          const cursor = held();
          if (!cursor || remaining <= 0) break;
          if (describe(cursor, silk).key !== item.key) throw new Refusal("Cursor changed during transfer");
          const dest = window.slots[slot];
          if (dest && describe(dest, silk).key !== item.key) continue;
          const move = Math.min(remaining, item.max - (dest?.count ?? 0), cursor.count);
          if (move <= 0) continue;
          if (move === Math.min(cursor.count, item.max - (dest?.count ?? 0))) await click(slot, 0);
          else for (let i = 0; i < move; i++) await click(slot, 1);
          remaining -= move;
        }
        if (window.selectedItem) await click(stack.slot, 0);
        if (window.selectedItem) throw new Refusal("Could not return the held stack to its source slot");
      }
      if (remaining !== 0) throw new Refusal("Inventory changed during transfer");
    }
  }

  async placeEnder(point: Point, before: () => Promise<void>): Promise<void> {
    await this.arrive(point);
    const below = { ...point, y: point.y - 1 };
    await this.go(below, "block");
    const bot = this.player(point);
    const floor = this.block(below);
    if (this.block(point)?.name !== "air" || this.block({ ...point, y: point.y + 1 })?.name !== "air" ||
        floor?.boundingBox !== "block" || bot.entity.position.floored().equals(vec(point))) {
      throw new Refusal("Approved Ender pad is obstructed");
    }
    const item = bot.inventory.items().find(i => i.name === "ender_chest" && describe(i, undefined).plain);
    if (!item) throw new Refusal("Courier does not have a portable Ender Chest");
    const count = this.inventory().stacks.filter(i => i.material === "ender_chest" && i.plain).reduce((n, s) => n + s.count, 0);
    await bounded(bot.equip(item, "hand"), 3000, () => new Disconnected());
    if (bot.heldItem?.name !== "ender_chest" || this.block(point)?.name !== "air") throw new Refusal("Ender placement precondition changed");
    await before();
    if (this.player(point) !== bot || this.block(point)?.name !== "air" || this.block(below)?.stateId !== floor.stateId) {
      throw new Refusal("Ender placement precondition changed");
    }
    await bounded(bot.placeBlock(floor, faces[1]!), 7000, () => new Refusal("Ender placement was not verified"));
    await this.session.ticks(bot, 4);
    if (this.block(point)?.name !== "ender_chest" ||
        this.inventory().stacks.filter(i => i.material === "ender_chest" && i.plain).reduce((n, s) => n + s.count, 0) !== count - 1) {
      throw new Refusal("Server did not verify portable Ender Chest placement");
    }
  }

  async reclaimEnder(point: Point, stillOwned: () => boolean): Promise<void> {
    await this.go(point, "block");
    const bot = this.player(point);
    const block = this.block(point);
    const tool = this.inventory().stacks.find(item => item.silkUses > 0);
    const actualTool = tool && bot.inventory.slots[tool.slot];
    if (!stillOwned() || block?.name !== "ender_chest" || !actualTool) throw new Refusal("Portable Ender Chest or Silk Touch tool is unavailable");
    const count = this.inventory().stacks.filter(i => i.material === "ender_chest" && i.plain).reduce((n, s) => n + s.count, 0);
    await bot.equip(actualTool, "hand");
    // Callers only pass placements proven in this uninterrupted session, on an exclusive approved pad.
    if (!stillOwned() || this.block(point)?.name !== "ender_chest" || !bot.heldItem ||
        describe(bot.heldItem, bot.registry.enchantmentsByName.silk_touch?.id).silkUses <= 0) {
      throw new Refusal("Portable Ender reclaim precondition changed");
    }
    try { await bounded(bot.dig(block, true, "raycast"), 18_000, () => new Refusal("Portable Ender Chest could not be reclaimed")); }
    catch (error) { bot.stopDigging(); throw error; }
    if (this.block(point)?.name !== "air") throw new Refusal("Portable Ender Chest removal was not verified");
    // Walk into pickup range; do not claim the block item was recovered just because the block broke.
    const route = pathfinder(bot);
    try {
      await bounded(route.goto(new pathfinderPackage.goals.GoalNear(point.x, point.y, point.z, 1)),
        6000, () => new Refusal("Could not reach the portable Ender Chest item"));
      for (let i = 0; i < 5; i++) {
        await this.session.ticks(bot, 5);
        const held = this.inventory().stacks.filter(s => s.material === "ender_chest" && s.plain).reduce((n, s) => n + s.count, 0);
        if (held >= count + 1) return;
      }
    } finally { route.setGoal(null); }
    throw new Refusal("Ender Chest item recovery was not verified");
  }
}
