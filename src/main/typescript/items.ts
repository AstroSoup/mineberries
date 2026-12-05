import { createHash } from "node:crypto";
import type { Item } from "prismarine-item";
import { normalizedMaterial, type ItemAmount } from "./wire.js";
import { Refusal } from "./util.js";

export interface Count {
  key: string;
  material: string;
  count: number;
  max: number;
  plain: boolean;
}
export interface Stack extends Count {
  slot: number;
  silkUses: number;
}
export interface Inventory {
  slots: number;
  stacks: Stack[];
}

interface Component { type: string; data: unknown }
type ModernItem = Item & { components?: Component[]; removedComponents?: { type: string }[] };

function canonical(value: unknown): unknown {
  if (typeof value === "bigint") return { bigint: String(value) };
  if (Array.isArray(value)) return value.map(canonical);
  if (value && typeof value === "object") {
    return Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b)).map(([k, v]) => [k, canonical(v)]));
  }
  return value;
}

export function describe(item: ModernItem, silkTouchId: number | undefined, slot = item.slot): Stack {
  const components = item.components ?? [];
  const removed = item.removedComponents ?? [];
  const material = normalizedMaterial(item.name);
  const plain = !item.nbt && !item.metadata && !components.length && !removed.length;
  const key = plain ? material : `${material}:${createHash("sha256").update(JSON.stringify(canonical([
    item.metadata, item.nbt,
    [...components].sort((a, b) => a.type.localeCompare(b.type)),
    [...removed].sort((a, b) => a.type.localeCompare(b.type)),
  ]))).digest("hex")}`;
  const data = components.find(c => c.type === "enchantments")?.data as
    { enchantments?: { id: number; level: number }[] } | undefined;
  const silk = material.endsWith("_pickaxe") && silkTouchId !== undefined &&
    data?.enchantments?.some(e => e.id === silkTouchId && e.level >= 1);
  const maximum = components.find(c => c.type === "max_stack_size")?.data ?? item.stackSize;
  if (typeof maximum !== "number" || !Number.isSafeInteger(maximum) || maximum < 1 || maximum > 99 ||
      !Number.isSafeInteger(item.count) || item.count < 1 || item.count > maximum) {
    throw new Refusal("Unsupported live item stack size");
  }
  return {
    key, material, count: item.count, max: maximum, plain, slot,
    silkUses: silk ? Math.max(0, item.maxDurability - item.durabilityUsed) : 0,
  };
}

export function digest(items: readonly Count[]): Count[] {
  const sums = new Map<string, Count>();
  for (const item of items) {
    const old = sums.get(item.key);
    sums.set(item.key, {
      key: item.key, material: item.material, max: item.max, plain: item.plain, count: (old?.count ?? 0) + item.count,
    });
  }
  return [...sums.values()].filter(x => x.count > 0).sort((a, b) => a.key.localeCompare(b.key));
}

export function subtract(all: readonly Count[], portion: readonly Count[]): Count[] {
  const left = new Map(digest(all).map(v => [v.key, v]));
  for (const item of digest(portion)) {
    const have = left.get(item.key);
    if (!have || have.count < item.count) throw new Refusal("Observed inventory does not contain the expected items");
    have.count -= item.count;
  }
  return [...left.values()].filter(i => i.count > 0);
}

export function equalCounts(a: readonly Count[], b: readonly Count[]): boolean {
  const left = digest(a), right = digest(b);
  return left.length === right.length && left.every((item, i) => item.key === right[i]?.key && item.count === right[i]?.count);
}

export function slotsRequired(items: readonly Count[]): number {
  return digest(items).reduce((sum, item) => sum + Math.ceil(item.count / item.max), 0);
}

export function roomFor(inventory: Inventory, item: Count): number {
  return (inventory.slots - inventory.stacks.length) * item.max +
    inventory.stacks.filter(stack => stack.key === item.key).reduce((sum, stack) => sum + stack.max - stack.count, 0);
}

export function fits(inventory: Inventory, items: readonly Count[]): boolean {
  const incoming = digest(items);
  return incoming.reduce((slots, item) => {
    const spare = inventory.stacks.filter(s => s.key === item.key).reduce((total, s) => total + s.max - s.count, 0);
    return slots + Math.ceil(Math.max(0, item.count - spare) / item.max);
  }, 0) <= inventory.slots - inventory.stacks.length;
}

export class Catalog {
  private readonly materialToId: Map<string, number>;

  constructor(entries: readonly { material: string; itemId: number }[]) {
    this.materialToId = new Map(entries.map(item => [item.material, item.itemId]));
  }

  amounts(items: readonly Count[]): ItemAmount[] {
    const sums = new Map<string, ItemAmount>();
    for (const item of items) {
      const material = item.material;
      const itemId = item.plain ? this.materialToId.get(material) ?? null : null;
      const key = `${itemId}:${material}`;
      const old = sums.get(key)?.quantity ?? 0;
      sums.set(key, { itemId, material, quantity: old + item.count });
    }
    return [...sums.values()].sort((a, b) => a.material.localeCompare(b.material) || (a.itemId ?? 0) - (b.itemId ?? 0));
  }

  /** The Service A task owns these identities; the configured catalog only describes other items. */
  withManifest(items: readonly ItemAmount[]): Catalog {
    const materials = new Map(this.materialToId);
    for (const line of items) {
      if (line.itemId === null) continue;
      const key = normalizedMaterial(line.material);
      for (const [material, id] of materials) if (id === line.itemId && material !== key) materials.delete(material);
      materials.set(key, line.itemId);
    }
    return new Catalog([...materials].map(([material, itemId]) => ({ material, itemId })));
  }

  manifest(items: readonly ItemAmount[]): Map<string, ItemAmount> {
    const manifest = new Map<string, ItemAmount>();
    for (const amount of items) {
      const material = normalizedMaterial(amount.material);
      if (amount.itemId === null || this.materialToId.get(material) !== amount.itemId ||
          !Number.isSafeInteger(amount.quantity) || amount.quantity > 2_147_483_647 || manifest.has(material)) {
        throw new Refusal("Manifest does not match the configured catalog");
      }
      // Results for missing or loaded quantities mirror the spelling A supplied.
      manifest.set(material, { itemId: amount.itemId, material: amount.material, quantity: amount.quantity });
    }
    return manifest;
  }
}
