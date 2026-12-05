import type { Notice, Session } from "./bot.js";
import { Job } from "./job.js";
import type { Store } from "./store.js";
import { Disconnected, log, Mutex, pause, Refusal } from "./util.js";
import type { Task } from "./wire.js";

type BankTask = Task<"banker.send_verification_code" | "banker.collect_payment" | "banker.send_payment">;
interface Receipt { side: "incoming" | "outgoing"; peer: string; cents: number }
type Watch = { cents: number; connection: number; started: number; until: number; notice?: Notice; tainted: boolean; gap: boolean };
interface BankEvidence { result?: object; denial?: true }

export function asCents(text: string): number | undefined {
  if (!/^(?:\d+|\d{1,3}(?:,\d{3})+)(?:\.\d{1,2})?$/.test(text)) return;
  const [whole, fraction] = text.replaceAll(",", "").split(".");
  const cents = Number(whole) * 100 + Number((fraction ?? "").padEnd(2, "0"));
  return Number.isSafeInteger(cents) && cents > 0 && cents <= 999_999_999_999 ? cents : undefined;
}

export function parseReceipt(notice: Notice): Receipt | undefined {
  if (notice.position !== "system" || notice.sender != null) return;
  const incoming = /^GemsEconomy> You were paid ([\d,.]+) BlockCoins? from ([A-Za-z0-9_]{3,16})\.$/.exec(notice.text);
  const outgoing = /^GemsEconomy> You paid ([\d,.]+) BlockCoins? to ([A-Za-z0-9_]{3,16})\.$/.exec(notice.text);
  const match = incoming ?? outgoing;
  if (!match) return;
  const cents = asCents(match[1]!);
  if (cents !== undefined) return { side: incoming ? "incoming" : "outgoing", cents, peer: match[2]!.toLowerCase() };
}

function money(cents: number): string { return `${Math.floor(cents / 100)}.${String(cents % 100).padStart(2, "0")}`; }

export class Banker {
  private readonly commands = new Mutex();
  private readonly watches = new Map<string, Watch>();
  private readonly unmatched = new Set<string>();
  private storageFailed = false;

  constructor(readonly session: Session, private readonly store: Store, private readonly trustObservationTime: boolean) {
    session.onNotice(notice => {
      const receipt = parseReceipt(notice);
      if (receipt?.side !== "incoming") return;
      const current = this.watches.get(receipt.peer);
      if (current && !current.gap && !current.tainted && !current.notice && current.cents === receipt.cents &&
          notice.connection === current.connection && notice.at >= current.started && notice.at <= current.until) {
        current.notice = notice;
        return;
      }
      if (current) current.tainted = true;
      this.unmatched.add(receipt.peer);
      void this.store.unmatched(receipt.peer, receipt.cents, new Date(notice.at).toISOString())
        .catch(() => { this.storageFailed = true; log("bank_receipt_storage_failed"); });
    });
    session.onGap(() => { for (const watch of this.watches.values()) watch.gap = true; });
  }

  async run(task: BankTask, job: Job): Promise<void> {
    const kind = task.type === "banker.send_payment" ? "pay" : task.type === "banker.collect_payment" ? "collect" : "otp";
    const prior = await this.store.actionEvidence<BankEvidence>(job.id, kind);
    const payer = task.type === "banker.collect_payment" ? task.payload.payerNickname.toLowerCase() : undefined;
    if (prior) {
      if (prior.evidence?.result) await job.complete(prior.evidence.result, payer ? { releaseCollection: payer } : {});
      else if (prior.evidence?.denial) await job.fail("Server rejected the command before delivery or transfer", false);
      else await job.fail("Game command outcome requires reconciliation; not repeated", true);
      return;
    }
    if (payer) await this.store.endCollection(payer, job.id);
    await job.check();
    if (kind !== "otp" && (!this.trustObservationTime || this.storageFailed)) {
      throw new Refusal("Live payment observation is not enabled or its evidence store is unavailable");
    }
    const budget = task.type === "banker.send_verification_code" ? 120 : task.type === "banker.collect_payment"
      ? Math.min(900, task.payload.timeoutSeconds) : 0;
    const deadline = budget ? Math.min(Date.now() + budget * 1000, task.expiresAt ? Date.parse(task.expiresAt) : Infinity) : Infinity;
    if (!(deadline > Date.now())) throw new Refusal("Task deadline has expired");
    await job.accepted(this.session.nickname);
    if (task.type === "banker.send_verification_code") {
      const { nickname, code } = task.payload;
      if (!/^\d{6}$/.test(code)) throw new Refusal("Verification code is not six ASCII digits");
      await this.command(job, "otp", nickname, () => this.session.player().whisper(nickname, `Mineberries code: ${code}`),
        n => n.position === "chat" && n.sender == null &&
          (n.translate === "You whisper to %s: %s" || n.translate === "commands.message.display.outgoing") &&
          n.text === `You whisper to ${nickname}: Mineberries code: ${code}`,
        n => ({ nickname, deliveredAt: new Date(n.at).toISOString() }), deadline);
      return;
    }
    const cents = asCents(String(task.payload.amount));
    if (cents === undefined) throw new Refusal("Amount cannot be represented in BlockCoin cents");
    if (task.type === "banker.send_payment") {
      const { recipientNickname } = task.payload;
      if (recipientNickname.toLowerCase() === this.session.nickname.toLowerCase()) throw new Refusal("Cannot pay the banker itself");
      await this.command(job, "pay", recipientNickname, () => this.session.player().chat(`/gpay ${recipientNickname} ${money(cents)} BlockCoins`),
        n => {
          const receipt = parseReceipt(n);
          return receipt?.side === "outgoing" && receipt.peer === recipientNickname.toLowerCase() && receipt.cents === cents;
        },
        n => ({ recipientNickname, amount: cents / 100, paidAt: new Date(n.at).toISOString() }), Infinity, cents);
      return;
    }
    await this.collect(job, task.payload.payerNickname, cents, deadline);
  }

  private command(job: Job, kind: "otp" | "pay", nickname: string, issue: () => void, matches: (notice: Notice) => boolean,
    resultFrom: (notice: Notice) => object, deadline: number, cents?: number): Promise<void> {
    return this.commands.run(async () => {
      await job.check();
      const bot = this.session.player();
      if (kind === "otp" && !bot.players[nickname]) throw new Refusal("Verification recipient is not online", true);
      if (kind === "pay" && await this.store.pendingPayout(job.id)) throw new Refusal("An earlier payout still requires reconciliation");
      if (Date.now() >= deadline) throw new Refusal("Task deadline has expired");
      const epoch = this.session.connection;
      const until = Math.min(Date.now() + 12_000, deadline);
      let observation: Notice | undefined;
      let denied = false;
      let gap = false;
      let active = false;
      const off = this.session.onNotice(notice => {
        if (!active || notice.connection !== epoch || notice.at > until || observation || denied) return;
        if (matches(notice)) observation = notice;
        else if (notice.position === "system" && notice.sender == null &&
          (kind === "otp" ? notice.text === "No player was found" :
            /^GemsEconomy> (?:You don't have (?:permission to (?:do this|pay BlockCoins)\.|enough BlockCoins!)|Not a valid amount\.)$/.test(notice.text))) {
          denied = true;
        }
      });
      const offGap = this.session.onGap(() => { gap = true; });
      try {
        const intent = await job.before(kind, { nickname, ...(cents === undefined ? {} : { cents }) });
        if (job.signal.aborted || gap || this.session.player() !== bot || Date.now() >= until) throw new Disconnected();
        active = true;
        issue();
        while (!observation && !denied && !gap && Date.now() < until && !job.signal.aborted) await pause(100, job.signal);
        if (observation) {
          const result = resultFrom(observation);
          await this.store.observe(intent, { result });
          await job.complete(result);
        } else if (denied) {
          await this.store.observe(intent, { denial: true });
          await job.fail("Server rejected the command before delivery or transfer", false);
        } else {
          await job.fail("Game command outcome requires reconciliation; not repeated", true);
        }
      } finally { off(); offGap(); }
    });
  }

  private async collect(job: Job, nickname: string, cents: number, deadline: number): Promise<void> {
    const key = nickname.toLowerCase();
    let started = false;
    try {
      let intent = "";
      let watch!: Watch;
      await this.commands.run(async () => {
        await job.check();
        const bot = this.session.player();
        const connection = this.session.connection;
        const online = Object.keys(bot.players).find(player => player.toLowerCase() === key);
        if (!online || Date.now() >= deadline) throw new Refusal("Payer is not online or collection has expired", true);
        if (this.unmatched.has(key) || !await this.store.beginCollection(key, job.id)) {
          throw new Refusal("Payer has a pending or unreconciled payment");
        }
        intent = await job.before("collect", { nickname, cents });
        if (job.signal.aborted || !this.session.ready() || this.session.connection !== connection) throw new Disconnected();
        watch = { cents, connection, started: Date.now(), until: deadline, gap: false, tainted: false };
        this.watches.set(key, watch);
        started = true;
        bot.whisper(online, `Mineberries payment: /gpay ${this.session.nickname} ${money(cents)} BlockCoins`);
      });
      while (!watch.notice && !watch.gap && !watch.tainted && Date.now() < deadline && !job.signal.aborted &&
          !await job.cancelled()) await pause(250, job.signal);
      if (watch.notice && !watch.tainted && !this.storageFailed) {
        const result = { payerNickname: nickname, amount: cents / 100, paidAt: new Date(watch.notice.at).toISOString() };
        await this.store.observe(intent, { result });
        await job.complete(result, { releaseCollection: key });
      } else {
        await job.fail("No unambiguous payment receipt was established; keep the payer fenced", true);
      }
    } catch (error) {
      if (!started) {
        await this.store.endCollection(key, job.id);
      }
      throw error;
    } finally { this.watches.delete(key); }
  }
}
