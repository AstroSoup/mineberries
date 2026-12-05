import { digest } from "./items.js";
import { type Store, type Work } from "./store.js";
import { type MoveJournal } from "./world.js";
import { Cancelled, Disconnected } from "./util.js";
import type { Disposition, ItemAmount, Point } from "./wire.js";

export class Job {
  constructor(readonly store: Store, readonly work: Work, readonly signal: AbortSignal) {}

  get task() { return this.work.task; }
  get id() { return this.task.messageId; }
  get previous() { return this.work.checkpoint; }
  get bot() { return this.work.bot; }

  cancelled(): Promise<boolean> { return this.store.cancelled(this.id); }

  async check(): Promise<void> {
    if (this.signal.aborted) throw new Disconnected();
    if (await this.cancelled()) throw new Cancelled();
  }

  accepted(bot: string, assign = false): Promise<void> {
    return this.store.emit(this.task, "ACCEPTED", { bot }, assign ? { assign: bot } : {});
  }

  progress(stage: string): Promise<void> { return this.store.emit(this.task, "PROGRESS", { stage }); }

  complete(payload: object, options?: {
    disposition?: Disposition; releaseCollection?: string;
    locker?: { id: string; phase: "loaded" | "unloaded"; manifest: ItemAmount[] };
  }): Promise<void> {
    return this.store.emit(this.task, "COMPLETED", payload, options);
  }

  fail(message: string, outcomeUnknown: boolean, retryable = false): Promise<void> {
    return this.store.emit(this.task, "FAILED", { message, outcomeUnknown, retryable: outcomeUnknown ? false : retryable });
  }

  before(kind: string, detail: object, recovery = false): Promise<string> {
    if (this.signal.aborted) throw new Disconnected();
    return this.store.intent(this.id, kind, detail, recovery);
  }

  move(kind: string, point: Point, recovery = false, guard?: () => void): MoveJournal {
    return {
      before: snapshot => this.before(kind, {
        point, chest: digest(snapshot.chest.stacks), player: digest(snapshot.player.stacks),
      }, recovery),
      verified: (id, snapshot) => this.store.observe(id, {
        chest: digest(snapshot.chest.stacks), player: digest(snapshot.player.stacks),
      }),
      ...(guard ? { guard } : {}),
    };
  }

  save(checkpoint: object): Promise<void> { return this.store.checkpoint(this.id, checkpoint); }
}
