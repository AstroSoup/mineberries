# Service A delivery API

Use [the external integration checklist](delivery-integration-gaps.md) before
running orders against a live game server.

Use the [account API](account-api.md) to obtain the HTTPS session cookie. The
participant endpoints require `order.view_own` **and** that the session's user ID
matches the order's customer or seller. The administrative endpoints require
`orders.view_all`. These are explicit role permissions. The production buyer
and seller roles grant participant reads; only the separately provisioned
administrative role grants administrative reads by default.

| GET resource | Response | Query parameters |
|---|---|---|
| `/orders` | Orders involving the signed-in user | `status`, `beforeId`, `limit` |
| `/orders/{orderId}` | Stored order, requested points, payment and confirmation times, and price snapshots for each line | — |
| `/orders/{orderId}/history` | Recorded status transitions | `afterId`, `limit` |
| `/orders/{orderId}/events` | Server-Sent Events from committed status history | `Last-Event-ID` request header |
| `/admin/orders` | Orders visible to the administrative permission holder | `userId`, `status`, `beforeId`, `limit`, RFC 3339 `from` and `to` (up to 31 days) |
| `/admin/orders/{orderId}` | Same order detail without participant restriction | — |
| `/admin/orders/{orderId}/history` | Same status history without participant restriction | `afterId`, `limit` |

`userId` matches either participant. `status` is an exact stored order status
such as `IN_TRANSIT` or `COMPLETED`. List pages are newest order ID first.
History pages are oldest transition ID first. Pagination defaults to 20 entries
and accepts a size of 1–100. Send the previous response's `nextCursor` as
`beforeId` for a list or `afterId` for a history, keeping the other filters.
A `null` cursor ends the current result. For example:

```http
GET /orders?status=IN_TRANSIT&limit=20
GET /admin/orders?userId=42&beforeId=120
GET /orders/73/history?afterId=55
```

Details use stored `total_price` and `order_item.unit_price`, not current
catalog prices. `goodsPrice` and `deliveryFee` are separate; only P2P has a fee.
Legacy rows without a fee snapshot report the stored total as goods and a zero
fee. A P2P quote is for the whole manifest, not per-line prices.
The requested points are not tracked courier positions or proof of custody.
Dates reflect the existing PostgreSQL `TIMESTAMP` columns and do not include an
offset (new writes use UTC). New workflow orders record an explicit creation
entry and subsequent changes come from the PostgreSQL trigger. Older rows are
not backfilled with events that were never recorded. History doesn't expose
raw internal reasons.

Invalid filters produce `400 invalid_order_query`, missing sessions produce
`401 authentication_required`, and missing permissions produce
`403 access_denied`. In the participant namespace, both an absent order and
one belonging to someone else return `404 order_not_found`. A visible order
with no status changes has an empty history.

OpenAPI: `/v3/api-docs` and `/v3/api-docs.yaml`. The `delivery` package has
separate `api`, `service`, `model`, and `persistence` layers; the read
repositories use JPA over the existing Liquibase schema.

## Mutation and tracking routes

| Method and route | Authority and effect |
|---|---|
| `POST /orders` | `order.create` for W2P, `order.intake` for P2W, `order.p2p` for P2P. Requires a caller-scoped `Idempotency-Key`. Returns `201` with ID, current status, goods price, fee and total. |
| `PUT /orders/{id}/offer` | Named P2P buyer. Body `{"accept":true}` starts collection (`order.create`); `false` refuses (`order.cancel_own`). |
| `POST /orders/{id}/cancel` | Participant with `order.cancel_own`. `202` acknowledges a request, and does not mean that payment or cargo was returned. |
| `PUT /orders/{id}/receipt` | W2P/P2P buyer with `order.confirm_receipt`, after verified delivery and without an active dispute. |
| `PUT /admin/orders/{id}/force-completion` | Non-participating operator with `order.force_complete`. Body `{"reason":"Verified with recipient"}`. Uses the same delivery, dispute and settlement checks as buyer receipt. |
| `GET /orders/{id}/tracking` | Participant with `order.track`: pickup, death, blocked-drop-off and position observations, dispute hold and verified delivery coordinates. |
| `GET /admin/orders/{id}/tracking` | Same tracking projection for operators with `orders.view_all`. |

Use the [session and CSRF protocol](account-api.md) on writes. A nonparticipant
cannot infer the existence of an order from participant command resources.
A `409` indicates incompatible state, possible ambiguous collection, unavailable
stock, or a request key reused with a different body. Retry a request with the
same key and payload; use a different key for an intentional repeat purchase.

```json
{
  "type": "WAREHOUSE_TO_PLAYER",
  "dropoff": { "world": "overworld", "x": 40, "y": 64, "z": 7 },
  "items": [{ "itemId": 15, "quantity": 4 }]
}
```

W2P accepts only a player `dropoff`; P2W accepts only a player `pickup`. Both
use a warehouse selected by A. P2P accepts `buyerId`, `pickup`, `dropoff`,
`items`, and positive `sellerPrice`. `items` contain one entry per active catalog
ID, up to 100 lines. A position in `tracking` is a last known observation
until `live: true` and is scoped to this dispatch, not to the courier's later
work. `deliveredContainer` is present only after a validated physical delivery,
and can differ from the requested drop-off for player destinations.

A warehouse must be in the requested player's world. Among eligible sites, A
chooses the nearest outbound warehouse that can supply all lines. Inbound
selection prefers the lowest committed occupancy ratio, breaking ties by
distance then warehouse ID. These are storage choices, not live courier
assignments.

Players supply exact chest coordinates; no per-order operator approval is needed.
The endpoints must be reachable by an ordinary courier, in the same supported
world, and the manifest must fit one Ender Chest. The configured server still
decides game-side access. Lease generations protect warehouse parcels. A
P2P destination may be a nonempty `STOCK` chest with room, but the deposit does
not purchase or credit platform stock.

### Reading the workflow

- **W2P:** Payment pending → queued → dispatch → verified delivery → receipt → closed.
  Stock is reserved when the order is created, and no order warehouse job is
  issued until funds qualify. W2P completion does not send money to a seller.
- **P2W:** Queue → full verified pickup → buyout authorized → exact warehouse
  parcel → supervisor intake → closed. The quote is the snapshotted buyout
  price and is returned as `goodsPrice`; no player payment is required
  (`totalPrice=0`). B leaves unrelated goods and excess in the source. A
  authorizes one `INTAKE` payment from the assigned courier's `PICKUP2` proof,
  not a bare pickup stage. Unload changes stock only. If purchased goods are
  returned, the order requires reconciliation, not another payment or an
  automatic clawback. Legacy orders keep their original intake-price rule.
- **P2P:** Offer → buyer decision → payment pending → queue → delivery →
  receipt or force-completion → financial settlement. The seller receives only
  the quote, not the fee. An empty pickup or a blocked destination followed by
  a verified return refunds the goods price; ordinary confirmed cancellation
  refunds the full captured amount. Verified full loss refunds the entire
  payment and gets a linked system case. P2W loss cannot authorize a refund.

`RECOVERING` means the courier reported death but has not established final
custody. `CANCELLING` means physical or financial work must acknowledge the
cancel. `RESTOCKING` requires a confirmed return from the warehouse parcel to
storage. `SETTLING` is a pending (or dispute-held) ledger operation; `REVIEW`
means an operator must investigate the evidence, not that any payment or cargo
can be assumed safe. Legacy orders can be read but do not enter the new
workflow without a migration of their business evidence.
