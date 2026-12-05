import { constants, privateDecrypt, type KeyObject } from "node:crypto";
import { Session } from "./bot.js";
import { validPassword, type Settings } from "./config.js";
import { digest, fits, type Count, type Inventory } from "./items.js";
import { Job } from "./job.js";
import type { CourierRow, Store } from "./store.js";
import type { Warehouses } from "./supervisor.js";
import { log, Mutex, now, Refusal } from "./util.js";
import { World } from "./world.js";
import type { Task } from "./wire.js";

type Gear = Settings["gear"];

export function gearShortfall(inv: Inventory, gear: Gear) {
  const count = (name: string) => inv.stacks.filter(i => i.material === name && i.plain).reduce((sum, i) => sum + i.count, 0);
  return {
    chests: Math.max(0, gear.enderChests - count("ender_chest")),
    food: Math.max(0, gear.minFood - count(gear.food)),
    pickaxe: !inv.stacks.some(item => item.silkUses >= gear.pickaxeUses),
  };
}

export function neededGear(current: Inventory, supply: Inventory, gear: Gear): Count[] {
  const missing = gearShortfall(current, gear);
  const pickaxe = missing.pickaxe ? [...supply.stacks].sort((a, b) => b.silkUses - a.silkUses)
    .find(i => i.silkUses >= gear.pickaxeUses) : undefined;
  return [
    ...digest(supply.stacks).flatMap(i => {
      const needed = i.plain ? i.material === "ender_chest" ? missing.chests : i.material === gear.food ? missing.food : 0 : 0;
      return needed ? [{ ...i, count: Math.min(needed, i.count) }] : [];
    }),
    ...(pickaxe ? [{ ...pickaxe, count: 1 }] : []),
  ];
}

export interface Member {
  row: CourierRow;
  world: World;
  busy: boolean;
  supply?: Promise<void>;
  nextSupply: number;
}
type RegistryTask = Task<"courier.manage_registration" | "courier.inspect_registry">;

export class Fleet {
  private readonly members = new Map<string, Member>();
  private readonly supplyLock = new Mutex();
  private rows: CourierRow[] = [];
  private stopped = false;

  constructor(private readonly settings: Settings, private readonly store: Store, private readonly sites: Warehouses,
    private readonly keys: ReadonlyMap<string, KeyObject>) {}

  private prepared(member: Member): boolean {
    try {
      const missing = gearShortfall(member.world.inventory(), this.settings.gear);
      return !missing.chests && !missing.food && !missing.pickaxe;
    } catch { return false; }
  }

  async refresh(): Promise<void> {
    if (this.stopped) return;
    this.rows = await this.store.couriers();
    const recover = this.rows.filter(r => r.assigned);
    const available = this.rows.filter(r => !r.assigned && !r.draining && !r.fenced);
    const active = [...recover, ...available.slice(0, Math.max(0, this.settings.courierLimit - recover.length))];
    for (const [key, member] of this.members) {
      if (!active.some(r => r.nickname.toLowerCase() === key) && !member.busy && !member.supply) {
        this.members.delete(key);
        await member.world.session.stop();
      }
    }
    for (const row of active) {
      const key = row.nickname.toLowerCase();
      let member = this.members.get(key);
      if (!member) {
        const password = await this.store.courierPassword(row.nickname);
        if (this.stopped) return;
        const session = new Session(this.settings.server, {
          nickname: row.nickname, password,
        });
        member = { row, world: new World(session), busy: false, nextSupply: 0 };
        this.members.set(key, member);
        session.start();
      }
      member.row = row;
      if (!row.assigned && !row.draining && !row.fenced && !member.busy && !member.supply &&
          member.world.session.ready() && member.nextSupply <= Date.now() && !this.prepared(member)) {
        const selected = member;
        selected.supply = this.supplyLock.run(() => this.resupply(selected)).catch(() => {
          log("courier_resupply_unavailable", { bot: row.nickname });
        }).finally(() => {
          delete selected.supply;
          selected.nextSupply = Date.now() + 15_000;
        });
      }
    }
  }

  pick(existing: string | null, world?: string): Member | undefined {
    if (existing) {
      const member = this.members.get(existing.toLowerCase());
      return member && !member.busy && !member.supply && member.world.session.ready() ? member : undefined;
    }
    return [...this.members.values()].find(m => !m.busy && !m.supply && !m.row.assigned && !m.row.draining &&
      !m.row.fenced && m.world.session.ready() && (!world || m.world.session.world() === world) && this.prepared(m));
  }

  async stop(): Promise<void> {
    this.stopped = true;
    await Promise.all([...this.members.values()].map(m => m.world.session.stop()));
    await Promise.allSettled([...this.members.values()].flatMap(m => m.supply ? [m.supply] : []));
  }

  async run(task: RegistryTask, job: Job): Promise<void> {
    await job.check();
    if (task.type === "courier.inspect_registry") {
      const couriers = (await this.store.couriers()).map(row => {
        const member = this.members.get(row.nickname.toLowerCase());
        const position = member?.world.position() ?? null;
        const state = position === null || (row.draining && !row.assigned) || row.fenced ? "OFFLINE"
          : row.assigned || member?.busy || member?.supply || !this.prepared(member!) ? "BUSY" : "READY";
        return { nickname: row.nickname, state, position: state === "OFFLINE" ? null : position };
      });
      await job.complete({ observedAt: now(), couriers });
      return;
    }
    const { nickname, action, credential } = task.payload;
    const reserved = [this.settings.banker.nickname, this.settings.supervisor.nickname];
    if (reserved.some(name => name.toLowerCase() === nickname.toLowerCase())) throw new Refusal("Nickname belongs to another bot role");
    if (action === "DRAIN") {
      await this.store.drain(nickname);
    } else {
      const existing = this.members.get(nickname.toLowerCase());
      if (existing?.busy || existing?.supply) throw new Refusal("Courier is still finishing work");
      const key = credential && this.keys.get(credential.keyId);
      if (!credential || !key) throw new Refusal("Courier credential key is not configured");
      let password: string;
      try {
        const bytes = privateDecrypt({
          key, padding: constants.RSA_PKCS1_OAEP_PADDING, oaepHash: "sha256", oaepLabel: Buffer.from(job.id, "ascii"),
        }, Buffer.from(credential.ciphertext, "base64"));
        try { password = new TextDecoder("utf-8", { fatal: true }).decode(bytes); }
        finally { bytes.fill(0); }
      } catch { throw new Refusal("Courier credential cannot be decrypted"); }
      if (!validPassword(password)) throw new Refusal("Courier credential is not a valid AuthMe password");
      await this.store.register(nickname, password);
      const old = this.members.get(nickname.toLowerCase());
      if (old && !old.busy && !old.supply) {
        this.members.delete(nickname.toLowerCase());
        await old.world.session.stop();
      }
    }
    await job.complete({ nickname, action });
  }

  private async resupply(member: Member): Promise<void> {
    const world = member.world;
    const position = world.position();
    if (!position || this.prepared(member)) return;
    const distance = (p: { x: number; z: number }) => Math.abs(position.x - p.x) + Math.abs(position.z - p.z);
    const sites = this.sites.sites.filter(s => s.bounds.from.world === position.world)
      .sort((a, b) => distance(a.entrance) - distance(b.entrance));
    const site = sites[0];
    if (!site) return;
    let discovered = await world.discover(site, false);
    if (!discovered.chests.some(c => c.role === "RESUPPLY")) {
      await world.go(site.entrance);
      discovered = await world.discover(site, false);
    }
    for (const { role, chest } of discovered.chests) {
      if (role !== "RESUPPLY" || this.prepared(member)) continue;
      const guard = () => {
        if (world.stockRole(site, chest) !== "RESUPPLY") throw new Refusal("Resupply label changed");
      };
      const view = await world.read(chest, guard);
      const take = neededGear(view.player, view.chest, this.settings.gear);
      if (!take.length || !fits(view.player, take)) continue;
      await world.move(chest, "take", take, {
        guard,
        before: () => this.store.beginResupply(member.row.nickname, chest.point),
        verified: id => this.store.finishResupply(id),
      });
    }
  }
}
