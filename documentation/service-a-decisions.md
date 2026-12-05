# Service A implementation decisions

Current product rules refine the coursework PDF: new P2W orders buy declared
goods at verified pickup, W2P never pays a seller, and P2P charges the quoted
delivery fee. Sections 11–19 describe the earlier implementation. The pickup
buyout replaces its intake-time purchase for orders quoted under migration 21.

## 11 — Marketplace access and the operations journal

- **Permissions are data, not a bypass for administrators.** Production used
  to seed only `ACCOUNT_SELF_SERVICE`; the buyer, seller, and admin permissions
  were demo data. The migration seeds just the policy, with no production
  users, tokens, or default administrative credentials. New confirmations
  assign self-service, `BUYER`, and `SELLER` atomically. Existing accounts keep
  their grants: migrating everyone automatically would recover privileges an
  operator could have intentionally removed. Provision the first administrator
  through an authorized SQL connection, for example:

  ```sql
  INSERT INTO user_role (user_id, role_id)
  SELECT u.user_id, r.role_id FROM app_user u CROSS JOIN role r
  WHERE u.user_id = :existing_confirmed_user_id AND u.status = 'ACTIVE' AND r.name = 'ADMIN'
  ON CONFLICT DO NOTHING;
  ```

- **Delegation is bounded.** Assign explicit roles to users and permission
  codes to custom roles. The built-ins have a fixed baseline so that a mistaken
  role edit does not affect every player or remove the admin recovery path.
  Custom-role editors may delegate only authority they already have.
  `admin.grant` is reserved for the built-in admin grant, and role assignment
  cannot target the actor. Revocations are checked against the database on the
  next request rather than cached in the session.
- **Account and audit changes share a transaction.** Administrator edits record
  the target ID, actor ID and changed field names, never values of credentials.
  Password edits and blocks revoke sessions. Unblocking does not resurrect old
  sessions. Self-edits use the committed Auth challenge and picture validation
  paths; they now write a matching private notification. Admins who can edit
  regular profiles cannot use password reset to take over a more privileged
  staff role. Pending orders are not canceled by a block.
- **Preserve the deployed account safeguards.** At this step Auth still proved
  the new Minecraft nickname on a rename, avoiding registration or payment
  being diverted to an unrelated game identity. It blocks deletion while
  unsettled obligations remain and uses soft deletion once they are clear.
  Migration 17 adds proof of the current identity. The deletion safeguard
  stays in force; no in-flight work is rewritten through an account operation.
  New workflows recheck account
  eligibility under the account locks also used by deletion.
- **Image policy for existing avatars stays compatible.** Self-service and
  administrator updates share the existing normalizer and 2 MiB PNG/JPEG
  database constraint. We do not silently make previously accepted avatar data
  inaccessible by switching its storage method. New files for other modules
  can use a separate persistent storage policy.
- **Operational visibility is durable but safe.** The same business transaction
  creates an incident and an inbox entry for each active authorized operator.
  Runtime diagnostics also include only incident identifiers and type so they
  remain useful outside PostgreSQL without exposing arbitrary payloads.

Verification: `UserManagementIntegrationTest`, `AuthIntegrationTest` and
`OrderReadIntegrationTest` passed on migration 11.

## 12 — Financial operations separate obligations from task state

The draft `payment` row is accounting for money actually received. Using it to
record an attempt would make queries and deletion guards count unfunded orders
as frozen funds. `financial_operation` instead links immutable obligations to
one task UUID and fixes its beneficiary, amount, and settlement kind. The
partial unique index on collection per payer closes the ambiguity in the in-game
payment system, where two transfers of the same amount convey no order reference.
An unresolved incoming attempt blocks further collection for that payer. An
authorized operator must investigate the external ledger; resolving the
notification alone is not financial evidence and cannot retry a transfer.

Banker continuations compare the physical paid timestamp to the buffered
deadline and match the original nickname and amount. A confirmed collection
writes one `FREEZE`; only a verified outgoing payment writes the corresponding
release or refund. A W2P release is local accounting, with no outgoing task.
Changing a user's nickname after submission does not change validation or create
a replacement payment. Observations of late, failed, and uncertain money work
have their own states; no such state can initiate another transfer automatically.
Transfers initiated by disputes use the same path, not a second banker owner.

Verification: `PaymentIntegrationTest` and `AccountDeletionIntegrationTest`
passed on migration 12.

## 13 — Warehouse authority, capacity, and physical evidence

The warehouse row is the coordination lock. Selection locks eligible active
sites in stable ID order and either reserves every line at one site or none. It trades
some parallelism for simple capacity and stock invariants, even when a balance
row doesn't yet exist. Catalog availability shows the largest single-site
balance, not the network total; a mixed cart still requires a write-time check.
Selection is separate from task submission. A future split would change the
reservation/parcel identity from order to shipment, with the order aggregating
their financial/custody results. Summing stock across warehouses in today's
selector would not be a valid extension: the order still has only one pickup
or intake and one settlement slot.
Stack sizes belong to materials and cannot change under existing reservations.
Inbound holds use the upper bound obtained by rounding each line up. Outbound
loaded goods hold return space until delivery or verified loss, so a return
doesn't depend on later stock demand. Rounding or a physical surplus can put a
warehouse over its planned capacity; that blocks new intake rather than silently
discarding goods that are already there.

Parcel allocation and release are explicit supervisor tasks. Two orders cannot
lease the same coordinates simultaneously in A; B must also exclude reserved
containers until a release verifies they are empty and safe to reuse. There is
no application-generated chest, fallback warehouse point, or lease TTL.
An invalid allocation or unconfirmed release remains visible to operators;
reusing the point automatically could mix unrelated cargo. At delivery time, a
warehouse-destination parcel cannot be substituted by a fallback near it.

An unload is a physical observation. The entire result is saved; accepted
quantities and the current per-line buyout prices are saved separately in the
same transaction as the purchase obligation. Surplus is not a second purchase,
and items remaining in the parcel consume no sellable stock. Leftovers keep the
lease and raise an incident; processing a second automatic intake would risk
counting the same physical move twice. Full or partial loss on P2W instead goes
through moderation. Outbound load shortages quarantine the corresponding
balance until a physical count is recorded.

Inventory compares immutable expected stock with the actual reported contents
and persists discrepancies even for a stale snapshot. A stale report cannot
quarantine a newer balance and schedules a fresh scan. A current shortage makes
the material unavailable at that warehouse but doesn't overwrite physical or
reserved quantities. Staff reconcile quantities with a recorded reason.
Catalog PNG/JPEG images use the avatar byte and dimension bounds, re-encoding
and the same PostgreSQL backup/restore model. This avoids privileged disk
writing and orphan media without requiring object storage on Helios.

Verification: `WarehouseIntegrationTest`, `ContractDriftTest` and
`PaymentIntegrationTest` passed on migration 13.

## 14 — Courier registration and independent custody projections

The old courier password column is removed rather than silently retained in the
new registry. Existing couriers must be re-enrolled, and backups made before
this migration may still contain old credentials and must be treated accordingly.
The registration endpoint requires a configured RSA recipient public key;
without this configuration it fails closed. B selects a private key by key ID,
so A needs no stored secret for decryption. Keep B's previous keys available
until all tasks using them are no longer in flight. Transport still requires
authenticated, access-controlled TLS connectivity to the broker; encryption
of one field is not a substitute. Neither game credentials nor ciphertext
belong in audit messages or API responses.

Readiness is a separate, live sample requested from B. A retains one
outstanding poll and never infers online status from a location or registration
acknowledgement. A stale/absent sample cannot create a new dispatch. The
dispatch budget is `max(1, floor(0.8 * configured_slots))`; unassigned requests
count against both that budget and the observed available couriers. Draining
makes a courier ineligible in A immediately and requests B to stop new
assignments. Already accepted work and its telemetry remain in the database.
Only the selected courier is bound through the task identity, never through an
A-side nickname guess or a position sample.

Rather than reinterpret legacy generic task cancellation as a physical
observation, `courier.transport_parcel` explicitly distinguishes cargo
dispositions. Every milestone has its own field, and the task event transaction
persists it after version checks. `POS1` cannot erase pickup or death.
Terminal evidence repeats the selected courier and the entire cargo summary
so out-of-order progress doesn't cause incorrect stock or refund decisions.
Delivery processes that projection, not a mutable future. The old
`courier.deliver_order` contract remains readable for compatibility but is
not the marketplace transport command.

Verification: `CourierIntegrationTest`, `ContractDriftTest`, `MetaRegistryTest`
and `AccountDeletionIntegrationTest` passed on migration 14.

## 15 — Moderation can authorize money, but cannot move it

The order row is the shared serialization point between case opening and any
decision that releases disputed funds. A case is orthogonal to the physical
order status: opening one should not replace evidence of cargo being in transit
or at a verified destination. Staff must take a case before deciding it, cannot
adjudicate their own orders, and must specify the amount, participant and
reason for an award. Payments consumes only that authorized row. Resolving an
incident or changing its inbox state cannot execute money or establish custody.

Verified full-loss refunds use the normal order settlement slot and have a
separate system case linked to that specific financial operation. A system case
has neither an opener nor a fake administrative identity. Explicit awards for
partial damage, discrepancies, or P2W loss remain distinct and do not alter
the standard settlement rules.

Evidence uses private normalized screenshots (PNG/JPEG, at most five per case,
2 MiB each). The case lock makes the per-case cap atomic, and database storage
avoids path traversal, orphan files and privileged writes. Both list and
download authorize the case and the attachment; the endpoint serves no public
keys and prohibits caching. Video and legacy file-key imports are not included
in this MVP. Logs and incidents have stable keyset pages and an explicit
UTC time window bounded to 31 days.

Verification: `ModerationIntegrationTest`, `PaymentIntegrationTest` and
`UserManagementIntegrationTest` passed on migration 15.

## 16 — Order commands coordinate durable projections

**Order before money.** W2P creates the order, prices, per-order stock hold
and collection in one database commit before any supervisor or courier work
can be submitted. P2P stores both contractual endpoints and commercial terms
at offer creation; collection begins only after the named buyer accepts those
terms. A caller-scoped idempotency key binds a canonical manifest and request
fields, not the current catalog price. Equal carts from the same user may be
separate orders; replaying a key with a different request is a conflict.
P2P declares catalog items only in the first version so both parties can see a
well-defined manifest. Nonstandard material can still be recorded as observed
physical cargo, not automatically treated as a contracted catalog item.

**Orchestration without nested broker ownership.** Payments, Warehouses and
Bot Management each consume their own task outcomes. Their transactions commit
one durable result projection. The Delivery reconciler locks only one order
at a time, reads committed results, and submits the next task and advances
state together. No in-memory callback is required to start a subsequent
step, and no cross-module callback needs to acquire the order lock from the
messaging task lock. This costs a bounded check delay but lets a new process
resume without replaying in-game actions. Poll order is based on the next
check timestamp so old blocked work does not starve newer orders.

**Custody before stock or settlement.** Positive terminal evidence must match
the exact dispatch and its endpoints. W2P/P2P complete only when the picked up
and located manifests both match the order. P2W permits different cargo than
the declaration but must deliver the entire observed cargo to the reserved
warehouse parcel; warehouse verification decides eligible lines. Player
fallbacks must be close to the agreed location, in the same world, and not the
original pickup. A return must be to the original container. An outbound
warehouse return requires an additional verified restock; a return to a
player's chest never increases warehouse stock. For W2P full loss the goods
were already debited when loaded, so a separate shortfall records the lost
quantity without debiting again or creating seller debt. Missing or partial
evidence can be disputable but never authorizes an automatic full-loss action.

**Cancellation and settlement.** Commands and the reconciler take the same
order lock as dispute open/close; cancellation messages are published without
that lock to avoid reversing the task lock order. Terminal delivery can win a
race against cancellation. Ordinary cancellation before handoff or after a
verified full return refunds the full captured amount; the only fee-retaining
P2P exits are the explicitly agreed empty pickup and blocked destination with
verified return. A late or uncertain collection does not reopen a cancelled
order. Unknown outgoing outcomes remain reviewable and are never resent.
Receipt and force-completion use the same guarded transition and insert the
payout obligation before releasing the order lock. An open claim prevents
authorization but cannot undo a transfer that has already been submitted.
The history trigger is preserved: it records the transition, while actor ID
and server-defined event type are separately audited. The operator's
justification is stored with that exact history row.

Verification: REST/real-broker tests exercised W2P completion, no-payment
watchdog, verified intake, P2P dispute hold and competing receipt decisions,
blocked return, and full loss with one linked refund. Order-read, contract,
and deletion regressions passed on migration 16.

## 17 — Prove the current game identity before a rename

A valid platform session is sufficient to request a rename, but not to
approve a new beneficiary. Proving only the new nickname let a stolen
session redirect the profile to a different game account, and proving only
the old nickname would let a legitimate user claim a new game name they
don't control. The first code goes to the current identity; a distinct
second code goes to the immutable target only when the first is accepted.
Each step binds the account, credential revision, challenge and recipient.
Case-only changes share one Minecraft identity and need only the first code.
Pre-existing incomplete renames cannot supply old-identity proof and are
rejected as stale. Delivery acknowledgements use the recipient captured per
dispatch so a reordered old acknowledgement doesn't affect the new code.
The backend returns the next verification step; no frontend was changed.

Soft deletion still requires clearing unresolved work, payouts, or claims.
An immediate tombstone would free the nickname while it is still needed for
money and game evidence. Blocking deletion (without consuming its challenge
or changing business state) preserves the deployed safety behavior and keeps
these financial references usable. Historical, resolved obligations survive
the eventual deletion.

Verification: `AuthIntegrationTest`, `AccountDeletionIntegrationTest` and
`UserManagementIntegrationTest` passed on migration 17.

## 18 — Separate delivery metadata from obsolete task payloads

Authentication preserves each issue's exact code deadline and delivery
metadata without retaining the banker task forever. Liquibase backfills the
deadline from the existing task, and the application captures it in the same
transaction for new issues. Business rows keep message UUIDs as correlation
IDs. They are not references requiring indefinitely retained wire payloads.
Cleanup removes processed terminal task rows older than the configurable
90-day cutoff, never pending/unprocessed tasks or ones with unsent outbox
records. The existing outbox retention is independent. Terminal continuations
that fail before `processed_at` are retried in place as well as recovered on
restart; this repeats the database continuation, not a financial or physical
task on B.

Verification: task-retention, upgrade from the deployed Auth schema, owned
continuation retry, and delivery restart tests passed. The restart test stops
and starts Service A after pickup with the same PostgreSQL and RabbitMQ
instances, then confirms one refund after evidence of return to the original
pickup container.

## 19 — Correlate collection by game identity, not only account ID

The existing per-account open-collection constraint stops concurrent attempts
under one application user. Minecraft payment evidence identifies a
case-insensitive nickname, not that user ID. When a nickname is relinquished
and reused, an unresolved operation still holds its original nickname
snapshot; a second collection using the name would reintroduce ambiguity.
The partial unique index excludes that overlap. The original sender, amount,
and plausible `paidAt` are all checked, without retargeting the in-flight task.
Incident review never fabricates a finding that a particular transfer occurred.

A verified P2W loss now closes the cancelled order when no dispute is open,
instead of leaving the active-order deletion guard permanently in force when
there is no purchase or payout. The retained loss disposition still permits
a formal claim after closure. It does not create an automatic payment or a
fake loss claimant. A warehouse operator can separately record physically
cleared quarantine space and ask for a verified empty intake parcel. Neither
action can create sellable goods or repeat the intake purchase.

## What the tests establish

Final verification on migrations 11–19: `./gradlew test --rerun --console=plain`
passed all 285 tests, with no failures, errors, or skips.

The application tests use real PostgreSQL and RabbitMQ (Testcontainers), not
H2 or an in-memory production adapter. At the Service A boundary:

| Test group | Observable assertions |
|---|---|
| `UserManagementIntegrationTest`, Auth tests | Credentials and actor-sensitive permissions, live session revocation, inbox ownership, old and new identity proofs, and deletion guards. |
| `WarehouseIntegrationTest` | Competing same-stock reservations, public vs protected views, preserved stale observations, capped purchase with an intake-time price, and quarantine corrections without sellable stock. |
| `PaymentIntegrationTest` | Captured money is frozen once; outgoing events match the stored nickname and amount. Late, stale and uncertain outcomes cannot dispatch, retarget, or silently duplicate a transfer. |
| `CourierIntegrationTest`, `ContractDriftTest` | The resolved recipient key decrypts the durable ciphertext; ordinary APIs return no credential. A drain retains accepted work. Versioned position/death events do not erase pickup. Contract examples are checked both against JSON Schema and the Java codec. |
| `ModerationIntegrationTest` | A case hold is durable. Unrelated players cannot fetch evidence, only one operator takes a case, and a duplicate decision/result cannot create a second payout. |
| `DeliveryWorkflowIntegrationTest`, `DeliveryRestartIntegrationTest` | State, stock, custody, money, and notifications are linked through real broker and database writes. Tests cover no-logistics-before-payment, watchdog expiry with a controlled clock, queue saturation, verified return and full loss, intake vs movement, receipt races, duplicate/out-of-order results, and process restart. |
| Migration and retention tests | Upgrade from an earlier schema preserves the live code deadline. Old processed tasks can expire without removing active/unsent work or invalidating authentication and order projections. |

These are Service A assertions over hand-published peer observations. They do
not verify game-side ownership, physical parcel recovery, real game-currency
timing, or production performance. See the [integration checklist](delivery-integration-gaps.md)
and [operations guide](marketplace-api.md) before enabling real orders.

## 20–21 — Self-service dispatch and pickup buyout

- Players select endpoints through the existing routes, not B's legacy
  allowlist. Version 2 carries the full manifest and warehouse generation.
  W2P and P2P remain frozen through delivery until the guarded receipt.
- A snapshots the new P2W quote when it creates the order. Exact full
  `PICKUP2` proof authorizes one buyout before warehouse unload. The supervisor's
  split result is stock-accounting evidence, and the old rule is retained for
  orders created before the pickup-buyout flag existed.
- B records fresh handoff proof with the custody checkpoint and relays events
  in durable sequence. Inventory ignores snapshots taken across pending stock
  work. Read-only registry polling can recover from an abandoned sample.
