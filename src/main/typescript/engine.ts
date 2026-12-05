import { Banker } from "./banker.js";
import { Courier } from "./courier.js";
import { Fleet, type Member } from "./fleet.js";
import { Job } from "./job.js";
import type { Store, Work } from "./store.js";
import { Supervisor } from "./supervisor.js";
import { Busy, Cancelled, Disconnected, log, pause, Refusal } from "./util.js";
import { supportsVersion } from "./wire.js";

type WorkHandler = { lane: string; execute: (job: Job) => Promise<void>; member?: Member };

export class Engine {
  private readonly active = new Map<string, Promise<void>>();
  private readonly lanes = new Set<string>();

  constructor(private readonly store: Store, private readonly fleet: Fleet, private readonly banker: Banker,
    private readonly supervisor: Supervisor, private readonly courier: Courier) {}

  async run(signal: AbortSignal): Promise<void> {
    let nextRefresh = 0;
    while (!signal.aborted) {
      try {
        if (Date.now() >= nextRefresh) {
          await this.fleet.refresh();
          nextRefresh = Date.now() + 1000;
        }
        for (const work of await this.store.pending()) {
          if (signal.aborted) break;
          const taskId = work.task.messageId;
          if (this.active.has(taskId) || this.active.size >= 48) continue;
          const handler = await this.handler(work);
          if (!handler || this.lanes.has(handler.lane)) continue;
          if (!await this.store.claim(taskId)) continue;
          if (handler.member) handler.member.busy = true;
          this.lanes.add(handler.lane);
          const workPromise = this.execute(work, handler, signal).finally(() => {
            if (handler.member) handler.member.busy = false;
            this.lanes.delete(handler.lane);
            this.active.delete(taskId);
          });
          this.active.set(taskId, workPromise);
        }
      } catch {
        if (!signal.aborted) log("worker_store_retry");
      }
      await pause(250, signal);
    }
    await Promise.allSettled(this.active.values());
  }

  private async handler(work: Work): Promise<WorkHandler | undefined> {
    const { task } = work;
    if (!supportsVersion(task)) return {
      lane: `version:${task.messageId}`, execute: job => job.fail("Unsupported Service B schema version", false),
    };
    switch (task.type) {
      case "courier.inspect_registry":
      case "courier.manage_registration":
        return { lane: "registry", execute: job => this.fleet.run(task, job) };
      case "banker.send_verification_code":
      case "banker.send_payment":
      case "banker.collect_payment": {
        const expired = task.expiresAt !== undefined && !(Date.parse(task.expiresAt) > Date.now());
        if (!this.banker.session.ready() && !expired && !work.cancelled && !await this.store.acted(task.messageId)) return;
        if (task.type === "banker.collect_payment" && !expired && !work.cancelled &&
            [...this.lanes].filter(lane => lane.startsWith("collection:")).length >= 16) return;
        const lane = task.type === "banker.collect_payment" ? `collection:${task.payload.payerNickname.toLowerCase()}` :
          task.type === "banker.send_payment" ? "payout" : "verification";
        return { lane, execute: job => this.banker.run(task, job) };
      }
      case "supervisor.run_inventory":
      case "supervisor.reserve_parcel_point":
      case "supervisor.release_parcel_point":
      case "supervisor.load_courier_parcel":
      case "supervisor.unload_courier_parcel":
        if (!this.supervisor.world.session.ready() && !work.cancelled && !await this.store.acted(task.messageId)) return;
        return { lane: "supervisor", execute: job => this.supervisor.run(task, job) };
      case "courier.transport_parcel":
      case "courier.deliver_order": {
        if ((work.cancelled && !work.checkpoint) || this.courier.hasFinalProof(work.checkpoint)) {
          return { lane: `terminal:${task.messageId}`, execute: job => this.courier.run(task, job) };
        }
        const member = this.fleet.pick(work.bot, this.courier.parameters(task).pickupContainer.world);
        if (!member) return;
        return {
          lane: `courier:${member.row.nickname.toLowerCase()}`, member,
          execute: job => this.courier.run(task, job, member),
        };
      }
    }
  }

  private async execute(work: Work, handler: WorkHandler, signal: AbortSignal): Promise<void> {
    const job = new Job(this.store, work, signal);
    try {
      await handler.execute(job);
    } catch (error) {
      try {
        if (signal.aborted || error instanceof Disconnected || error instanceof Busy) {
          await this.store.postpone(job.id, 1500);
          return;
        }
        const acted = await this.store.acted(job.id);
        if (error instanceof Cancelled && !acted) {
          await this.store.emit(job.task, "CANCELED", {});
        } else if (error instanceof Refusal) {
          await job.fail(error.publicMessage, acted, error.retryable);
        } else {
          log("task_needs_retry_or_review", { task: job.id, type: job.task.type });
          // Retry the state machine, not its game effects: each role checks its durable history first.
          await this.store.postpone(job.id, 4000);
        }
      } catch {
        log("task_state_unavailable", { task: job.id, type: job.task.type });
        // On a persistent database failure retain running state, for the next fenced startup.
        await this.store.postpone(job.id, 4000).catch(() => {});
      }
    }
  }
}
