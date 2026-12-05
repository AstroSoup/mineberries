# Service A marketplace and operations

Service A is the Java 21/Spring Boot application. It needs PostgreSQL 18 and
RabbitMQ; it does not simulate Minecraft. Start it as an unprivileged user with
the configuration in the [README](../README.md). Use one A instance, put it
behind HTTPS, keep database/broker secret handling out of shell history and
diagnostic traces, and provision the first admin on an existing confirmed
account using the SQL in [implementation decisions](service-a-decisions.md#11--marketplace-access-and-the-operations-journal).

All mutation requests below require HTTPS session and header CSRF except the
public GETs. Route-level authentication does not confer business permissions.
OpenAPI at `/v3/api-docs` carries the field shapes and route specifics.

## Users

- `GET /account/profile`, `GET /account/notifications` and
  `PUT /account/notifications/{id}/read` are self-service.
- A seller creating an offer can use `GET /account/buyers/{nickname}` for
  an exact, case-insensitive lookup of an eligible buyer. It returns only a
  nickname and ID, not an account directory or private profile.
- `/admin/users` lists accounts by nickname and pages by `afterId`.
  `/admin/users/{id}` supports protected reads and credential edits without
  player OTP. `/picture` replaces or clears an avatar. `PUT`/`DELETE /block`
  revokes sessions or lifts a block; lifting it does not reactivate old tokens.
- `/admin/roles`, `/admin/permissions` and `/admin/users/{id}/roles` expose
  named grants. Custom-role permissions and assignments are checked on each
  request. Built-in role policy cannot be replaced by a REST request.

## Catalog and warehouses

- Public `GET /catalog/categories`, `/catalog/items`, `/catalog/items/{id}`,
  and `/catalog/items/{id}/image`. Search `query`, filter by `category`
  (including descendants), `sort` by `name`, `-name`, `price`, or `-price`,
  and page with `offset` and `limit`. Available stock is single-warehouse
  availability, not a guarantee that a multi-item cart can be filled.
- `/admin/catalog/categories` and `/admin/catalog/items` support protected
  catalog mutations. Item modifications may need separate price or deactivation
  grants. Catalog images are bounded PNG/JPEG uploads sent as raw bodies.
- `/admin/warehouses` exposes sites and used/committed stack slots.
  `GET /admin/warehouses/{id}/stock` includes reservations/quarantine.
  `PUT /admin/warehouses/{id}/stock/{item}` takes absolute `quantity` and a
  counted-inventory `reason`; it cannot drop below an outstanding reservation.
  `PUT /admin/warehouses/{id}/quarantine` takes measured `slots` and a
  `reason`, adjusts capacity, and never changes sellable quantities.
  `/admin/warehouses/{id}/inventory` lists checks (including stale data) and
  accepts an on-demand scan. `GET /admin/warehouses/{id}/inventory/{check}/discrepancies`
  shows A's computed differences, scoped to the warehouse. Inventory compares
  against the captured stock revision and never blindly replaces the ledger.

## Payments

`GET /orders/{id}/payment` is scoped to the participant with `payment.view_own`.
`GET /admin/orders/{id}/payment` requires `payment.view_all`.
`GET /account/payouts` is recipient-only and lists outgoing game transfers;
it uses `beforeId` and `limit`. Financial states describe the **business
operation**, not whether RabbitMQ delivered a message. `UNKNOWN`, `LATE`,
and declined outgoing operations need investigation. Marking an incident read
or reviewed does not reconcile the external ledger or authorize retry.

## Couriers

`/admin/couriers` lists registry state, current eligibility and last-known
position, and accepts new registrations. `DELETE /admin/couriers/{id}` asks B
to drain the courier and removes it from A's available pool. If already
assigned, the courier is still visible as working until terminal evidence.
Replies do not disclose the credential or its encrypted payload. Re-enrol
legacy couriers; the old plaintext column was removed.

## Moderation and reports

- `/orders/{id}/disputes` opens or lists participant claims. `/disputes/{id}`
  and its `/evidence` resources require case access. Only the opener can add
  evidence while the case is open. Downloads are private and non-cacheable.
- `/admin/disputes` lists cases (optional order/status). Operators take a
  case with `PUT /admin/disputes/{id}/assignment` before submitting
  `POST /admin/disputes/{id}/decision`. An authorized award includes a
  participant `recipientId` and positive `amount`; rejection and review without
  an award do not send money.
- `PUT /admin/orders/{id}/loss-compensation` authorizes one audited award
  directly for a positively verified loss. It requires `compensation.assign`
  and `dispute.resolve` and does not replace the standard loss refund.
- `GET /admin/incidents` and `GET /admin/logs` take RFC 3339 `from` and `to`
  (inclusive start, exclusive end) bounded to 31 days. `PUT
  /admin/incidents/{id}/resolution` is a recorded review, not custody or money
  evidence. The admin inbox is `/admin/notifications` plus the per-ID `/read`
  write. Lists use `beforeId` and `limit` unless documented otherwise.

`GET /admin/orders/{id}/logistics` shows persisted courier evidence and, for
callers with `inventory.view`, supervisor work reports. After staff have
physically removed leftovers from a completed intake's parcel,
`POST /admin/orders/{id}/parcel/release` with `orders.view_all` and `warehouse.manage`
requests an empty check. The lease stays held until the supervisor confirms
it, and this action never increases stock or repeats the purchase. Clearing an
incident alone is not a substitute.

## Additional runtime settings

| Spring property | Default / purpose |
|---|---|
| `mineberries.delivery.p2p-fee` | `10.00`, captured when the offer is created |
| `mineberries.delivery.dispatch-slots` | `16`; at most `max(1, floor(0.8 × slots))` dispatched at a time |
| `mineberries.delivery.reconcile-interval` | `500ms`; durable order-step check interval |
| `mineberries.delivery.worlds` | Optional comma-separated world names accepted at checkout; align with B |
| `mineberries.delivery.sse-slots` | `256`; concurrent participant order event streams |
| `mineberries.courier.registry-interval` | `8s`; request the next sample when there is no outstanding poll |
| `mineberries.courier.freshness` | `25s`; after this the last sample cannot authorize dispatch |
| `mineberries.courier.credential-public-key` | Base64 X.509 RSA key from B; unset disables couriers registration, not the rest of A |
| `mineberries.courier.credential-key-id` | Key selector matched by B |
| `mineberries.warehouse.inventory-cron` | `0 */30 * * * *` UTC (`-` disables these periodic scans) |
| `mineberries.warehouse.change-scan` | `5s`; checks for warehouse stock revisions needing a scan |

The [local test stand](test-stand.md) collects A, B and PostgreSQL diagnostics
and exposes B readiness. Production diagnostics should collect application logs and `/actuator/health`
behind deployment access controls. Prefer PostgreSQL connection/health metrics
and log events without payloads; do not capture passwords, cookies, OTPs, SQL
binds, evidence bytes or broker bodies. Catalog and evidence bytes live inside
PostgreSQL backups, so protect those backups with the same access controls as
the application database. See [message-contract.md](message-contract.md) for
what a live Service B must support.

### Deployment checklist

1. Back up PostgreSQL and test the Liquibase upgrade on a copy. Do not mix
   old and new Service A versions against the same broker queues. Pre-existing
   orders without the new workflow projection stay read-only; do not create
   task/snapshot rows for them without verified business evidence. New database
   sessions use UTC for the draft schema's unzoned timestamps. Investigate the
   original zone before interpreting legacy timestamps from a non-UTC deployment.
2. Deploy compatible B consumers and confirm their vault/key availability
   before adding couriers. Configure the managed container locations and
   verify that courier identities cannot bypass game-side container access.
   Coordinates submitted by a player are not proof of game ACLs. Synchronize
   A and B clocks so observations can be matched against the originating work.
3. Use a staging profile and exercise cancellation, disconnect, inventory
   differences and uncertain payment outcomes. `REVIEW` and unknown ledger
   results intentionally do not fall back to an automatic transfer or a
   second move. Review the external records before deciding how to remediate.
4. Measure latency, queue behavior, and the map/registry refresh on the real
   deployment. Broker integration tests do not establish the coursework's
   latency or concurrency targets on Helios.
