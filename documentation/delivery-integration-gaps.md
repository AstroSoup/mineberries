# Delivery integration checklist

The [delivery API](delivery-api.md) now implements the three Service A routes.
[Implementation decisions](service-a-decisions.md) records how the original
design gaps below were resolved. Keep these distinctions when deploying:

- **A-side evidence:** Integration tests use PostgreSQL 18 and RabbitMQ.
  They publish peer events to A's real broker listener, but do not run Service B
  or demonstrate in-game custody, chat delivery, or movement.
- **B-side prerequisites:** Deploy compatible consumers for parcel reservation
  and release, warehouse load/intake, courier registry/configuration, and the
  custody-bearing `courier.transport_parcel` command. For cancellation, a
  generic `CANCELED` acknowledgement cannot establish a return. For death,
  B attempts recovery under the original task ID and reports the verified
  disposition. Verify that B enforces world/container access and assigns only
  authorized registered couriers. No production fallbacks simulate these facts.
- **Live check:** The [test stand](test-stand.md) defines a real Minecraft
  W2P → P2W → P2P scenario. For new P2W orders, the quoted payout starts on
  verified full pickup; unload is separate stock-accounting evidence.
- **Unresolved states:** Uncertain transfers, unknown custody, stale courier
  state, unverified parcel release, and old rows without workflow links remain
  fenced. Resolving a report or dispute is not proof of game-world effects.
  An uncertain transfer needs independent external ledger reconciliation;
  there is no blind retry, automatic compensation, or generic status override.
- **Performance:** Run actual workload and failure/failover tests on Helios
  and with B before claiming the PDF latency, polling and 200-marker targets.
  Local test timing does not certify these targets.

## Original design brief (before order writes)

The numbered notes below record which alternatives were considered at the
read-only milestone. They are historical, not current instructions or
outstanding approvals.

## 1. Stock and parcel allocation

**Blocks:** W2P creation without oversell, warehouse dispatch for W2P and P2W,
and release after cancellation. [`stock_item`](../src/main/resources/db/changelog/changes/01-schema.sql#L141)
has a total reserved quantity but no per-order reservation. The
[task catalog](message-contract.md#task-catalog) requires a `parcelPoint` for
loading or unloading and has no exclusive parcel allocation task.

- **Recommended:** Commit Warehouse's reservation/release/consume operations
  first. In the order transaction, lock the necessary stock rows in a consistent
  order, reserve all lines at one warehouse or none, and record the reservation
  against the order. Submit logistics only after qualifying collection on paid
  routes. Use the approved idea of a separate parcel allocation task with a
  stable allocation and explicit proof before reuse.
- **Alternative:** A future contract could make warehouse work allocate and
  prepare a parcel atomically, returning the exclusive container in its result.
  That would replace the separate allocation/prepare sequence and needs approval;
  it cannot be inferred from `LoadCourierParcel`'s current result.
- **Decision for P2W:** If a delivery reaches a fallback other than the reserved
  warehouse container, may A proceed with unloading there? Prefer forbidding
  fallback for a reserved warehouse destination unless the contract proves the
  actual container belongs to that warehouse and is reserved for that order.
  Otherwise keep the custody open for recovery. In all cases, parcel movement
  alone is not stock receipt.

## 2. Payment, offers, and dispute-safe settlement

**Blocks:** paid-route creation/dispatch, unpaid cancellation, receipt,
force-completion, and refunds. The [draft payment table](../src/main/resources/db/changelog/changes/01-schema.sql#L382)
represents frozen or settled funds, not collection attempts, and Delivery has
no committed payment or dispute-hold service. A P2P offer also has no
awaiting-buyer status in `delivery_order`.

- **Recommended:** Give Payments ownership of a durable collection operation
  linked to the order and task UUID. Have Payments confirm qualifying funds
  using `paidAt`, publish or apply the business transition transactionally, and
  leave uncertain outcomes for review. Delivery should not own banker task
  continuations. Model P2P offers as an explicit pre-payment order state and
  start collection only on acceptance. Use a single locked order transition
  for receipt and force-completion; it checks for disputes and creates one
  settlement obligation. Dispute opening must take the same order lock.
  Keep the database status-history trigger; record actor and reason separately
  in an audit entry in the same transaction. Use a buyer/seller-scoped
  idempotency key for retried creation requests, not a hash of the cart that
  would confuse a deliberate repeat purchase with a retry.
- **Collection correlation:** Avoid allowing two active collection attempts for
  the same payer unless the integration can distinguish their actual in-game
  transfers. The task UUID identifies the event, not which order an otherwise
  identical incoming transfer was intended for. Until an authoritative transfer
  reference is available, a single outstanding collection per payer is the
  safer policy to approve.
- **Alternatives:** Use an offer resource linked to the eventual order rather
  than adding a status. For cross-module completion, use a durable internal
  event consumed idempotently instead of a synchronous call in the same
  transaction. Neither option may depend on a transient future or event alone.
- **Decisions:** Should W2P start collection automatically at creation
  (recommended; otherwise a reserved but unconfirmed order could wait
  indefinitely), or after a separate buyer action? Should force-completion get a
  dedicated permission (recommended), or use the existing `orders.change_status`
  permission specifically for the audited receipt transition? For a confirmed
  P2P failure outside the approved empty-pickup, blocked-return, and full-loss
  cases, the refundable fee is known but the disposition of the seller-price
  portion is not. Decide explicitly between refund after evidenced safe return
  or hold that portion for review; do not infer it from a generic failure.
  Also confirm whether P2P can declare non-catalog goods: the current
  `order_item` rows require catalog IDs. For MVP, catalog-only declarations
  reuse that schema; supporting non-catalog declarations requires a separate
  manifest using Minecraft material identifiers.

## 3. Custody evidence and courier assignment

**Blocks:** pickup and rollback, empty pickup refunds, confirmed returns,
recovery after death or disconnect, and participant tracking. The current
[event catalog](message-contract.md#5-event-message) distinguishes task
completion, not all of these business facts: `ACCEPTED` names the bot;
`DROPOFF_BLOCKED` does not prove a return; `CANCELED` is empty; and `movedItems`
reports items moved into a destination, not a P2W purchase receipt. The draft
[`courier_task`](../src/main/resources/db/changelog/changes/01-schema.sql#L263)
requires a courier before dispatch and has no link to the messaging task UUID,
even though A must not choose the bot.

- **Recommended:** Persist a per-order dispatch linked to the task UUID before
  publishing, without a courier ID until assignment is observed. Either extend
  the draft dispatch row or create the existing courier-assignment row only on
  `ACCEPTED`. Enforce one active dispatch per order. Define versioned evidence for
  empty pickup, actual pickup, and a return to the original container, plus
  how to identify a failed/unconfirmed return. Prefer explicit terminal
  evidence for financial decisions that must survive missed intermediate
  observations; use manual recovery when evidence is unavailable.
- **Alternative:** Reuse the courier-only `PROGRESS.stage` string for trusted
  custody snapshots as well as `POS1|x|y|z|world` observations. For this option,
  specify which snapshots repeat the latest custody milestone so a newer
  position or terminal event cannot cause an earlier pickup fact to be lost.
  A bare free-text stage or death message is not sufficient.
- **A-side prerequisite:** Persist accepted non-terminal observations in the
  event transaction, after the version/dedup check, not in `onProgress` or a
  future callback. Tracking should use positions linked to the order's dispatch,
  not the courier's position while serving another order. Lock in a consistent
  order across commands and terminal handling: the existing terminal processing
  locks the task row before entering its continuation.
- **Decision:** Approve the authoritative evidence for pre-handoff rollback,
  verified return, and loss. Keep custody unresolved while that evidence is
  missing. Both cancellation and blocked drop-off return cargo to the original
  pickup container; a return to a player's chest must not increase warehouse
  stock. No generic task deadline is needed.

## 4. Durable queuing and capacity

**Blocks:** verified “no free courier” detection. A can count its dispatch
slots against the approved 80% threshold. Current task events cannot tell A
that an idle courier is connected and ready.

- **Recommended:** Keep a durable queue in A for orders awaiting an A-side
  slot. Count slots from dispatch commit until the courier work is released;
  do not count orders waiting for a slot. Let the existing task queue hold
  dispatched work until a bot accepts it. This requires accepting that A does
  not know live courier availability before dispatch.
- **Alternative:** Keep those orders in A until authoritative availability is
  observed. That requires an approved readiness contract and a Bot Management
  projection; a last-known position cannot be used as evidence of capacity.
- **Decision:** Confirm whether waiting in the task queue meets the no-free-courier
  requirement, or live readiness is a hard prerequisite for dispatch.

## 5. P2W intake and exceptions

**Blocks:** booking stock and paying for returned unload reports. A verified
`unloadedItems` report, not courier completion, is the purchase evidence.
Delivery needs Warehouse to record the full report, record eligible quantities
and discrepancies, and call Payments in that same business transaction.

- **Recommended:** Use a single finalized intake per order. Pay only the
  declared catalog items actually unloaded, capped by the declaration and valued
  at the intake snapshot. Keep `remainingItems` out of stock and out of the
  payable. Record surplus, unknown material, and shortages without making
  surplus sellable. Send unresolved leftovers to recovery/dispute review.
- **Alternative:** Introduce an audited supplemental intake for a later unload,
  with cumulative caps and separate, idempotent adjustments. This changes the
  current single intake-transfer rule and should only be introduced deliberately.
- **Decision:** Confirm whether the initial verified unload finalizes the
  purchase when items remain, or the supervisor can make a further intake
  before settlement. Neither policy authorizes automatic P2W loss compensation,
  and W2P resale never generates a seller payout.

## Account prerequisite and verification

The [committed Auth rules](account-api.md) grant self-service only and reject
deletion while an order or other obligation is unresolved. This differs from
the earlier prompts on default marketplace grants and deletion. Leave Auth
unchanged here. The Users work must either provision marketplace roles
explicitly under the current policy (recommended for the first integration) or
change the registration/deletion policy in a separate reviewed change. For
new order writes, use the same participant-account locks as deletion and
recheck eligibility under those locks.

After these prerequisites are committed and the wire decisions approved,
verify a vertical slice with the actual REST layer, RabbitMQ, and PostgreSQL:
reserve → collect → dispatch → verify delivery → close for W2P. Then verify
P2W receipt/payout and P2P offer/receipt/refund. Include duplicate and reordered
events, a restart after pickup, empty pickup versus blocked-return settlement,
and receipt racing force-completion or a dispute. Assert order, stock, custody,
payment and task rows together. Under the current rules verify **one P2W
buyout after full verified pickup, no second payout at unload, no automatic
P2W loss compensation, and no W2P seller payout**.
