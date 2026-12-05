import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { test } from "node:test";
import { Banker } from "../../../build/libs/dist/banker.js";
import { Job } from "../../../build/libs/dist/job.js";

function fixture() {
  const notices = new Set(), gaps = new Set(), effects = new Map(), issued = [], events = [];
  const ship = (text, position = "system", translate) => {
    for (const fn of notices) fn({ text, position, translate, sender: null, at: Date.now(), connection: 1 });
  };
  const bot = {
    players: { buyer_test: {} },
    chat: command => { issued.push(command); session.delivery?.(command); },
    whisper: (nick, text) => { issued.push({ nick, text }); session.delivery?.(text); },
  };
  const session = {
    nickname: "banker_test", connection: 1, ready: () => true, player: () => bot,
    onNotice: fn => { notices.add(fn); return () => notices.delete(fn); },
    onGap: fn => { gaps.add(fn); return () => gaps.delete(fn); },
    disconnect: () => { for (const fn of gaps) fn(); },
  };
  const unmatched = [];
  const store = {
    cancelled: async () => false,
    actionEvidence: async id => [...effects.values()].find(effect => effect.taskId === id),
    intent: async (taskId, kind, data) => {
      const id = randomUUID();
      effects.set(id, { taskId, kind, data, evidence: null });
      return id;
    },
    observe: async (id, evidence) => { effects.get(id).evidence = evidence; },
    emit: async (_task, type, payload) => { events.push({ type, payload }); },
    pendingPayout: async () => false,
    beginCollection: async () => true,
    endCollection: async () => {},
    unmatched: async (payer, cents) => { unmatched.push({ payer, cents }); },
  };
  const banker = new Banker(session, store, true);
  const make = (type, payload) => ({ kind: "task", messageId: randomUUID(), schemaVersion: 1, type, payload });
  const execute = t => banker.run(t, new Job(store, { task: t }, new AbortController().signal));
  return { make, execute, session, ship, issued, events, effects, unmatched };
}

test("OTP preserves leading zeroes but the code is absent from the action and contract event", async () => {
  const f = fixture();
  f.session.delivery = text => f.ship(`You whisper to buyer_test: ${text}`, "chat", "You whisper to %s: %s");
  await f.execute(f.make("banker.send_verification_code", { nickname: "buyer_test", code: "000129" }));
  assert.equal(f.issued[0].text, "Mineberries code: 000129");
  assert.equal(f.events.at(-1).type, "COMPLETED");
  assert.equal(JSON.stringify([...f.effects.values(), ...f.events]).includes("000129"), false);
});

test("an interrupted payout is fenced and the same command is never sent again", async () => {
  const f = fixture();
  f.session.delivery = () => f.session.disconnect();
  const t = f.make("banker.send_payment", { recipientNickname: "buyer_test", amount: 0.01 });
  await f.execute(t);
  await f.execute(t);
  assert.deepEqual(f.issued, ["/gpay buyer_test 0.01 BlockCoins"]);
  assert.deepEqual(f.events.at(-1).payload, {
    message: "Game command outcome requires reconciliation; not repeated", outcomeUnknown: true, retryable: false,
  });
});

test("a matching live receipt can close a collection; unexpected notices are recorded separately", async () => {
  const f = fixture();
  f.ship("GemsEconomy> You were paid 3 BlockCoins from someone_else.");
  f.session.delivery = () => f.ship("GemsEconomy> You were paid 0.01 BlockCoins from buyer_test.");
  await f.execute(f.make("banker.collect_payment", { payerNickname: "buyer_test", amount: 0.01, timeoutSeconds: 900 }));
  assert.deepEqual(f.unmatched, [{ payer: "someone_else", cents: 300 }]);
  assert.equal(f.events.at(-1).payload.payerNickname, "buyer_test");
  assert.equal(f.events.at(-1).payload.amount, 0.01);
});
