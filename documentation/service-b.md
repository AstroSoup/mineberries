# Service B: commissioning and operation

Service B is a normal Minecraft Java 1.21.11 client. It uses AuthMe, GemsEconomy
(`BlockCoins`), Mineflayer and Pathfinder. It never reads or changes server
files, installs server plugins, grants itself permissions or uses OP. Service A
continues to own orders, stock accounting and settlement. See the versioned
[message contract](message-contract.md) and the [local test stand](test-stand.md).

## Start

1. Start the PostgreSQL and RabbitMQ dependencies as described in the [README](../README.md).
   Point `BOT_DB_*` exclusively at the separate B database. B creates its own
   tables and takes a PostgreSQL lock to exclude a second B instance. Match A's
   RabbitMQ vhost, names and delivery limit. For overridden names set
   `BOT_TASKS_QUEUE`, `BOT_EVENTS_QUEUE`, `BOT_TASKS_DLQ`, `BOT_EVENTS_DLQ`,
   `BOT_TASKS_DLX`, `BOT_EVENTS_DLX` and `BOT_RABBITMQ_DELIVERY_LIMIT` as needed.
2. Copy `config/service-b.example.json` to `config/service-b.local.json`.
   Replace the sample warehouse coordinates and IDs with the deployment
   fixtures and A's warehouse IDs. The optional catalog identifies unexpected
   materials; task manifests from A take precedence.
   `server.worlds` maps contract world names to exact
   level names sent by the server, not just to dimension types.
3. Use dedicated non-OP banker and supervisor accounts. Set their AuthMe
   password environment variables and `BOT_STORAGE_KEY` in a secret store
   (`openssl rand -base64 32` to create a key). Retain that key with access-controlled
   DB backups; changing it without re-encrypting loses access to live work and
   courier credentials. Keep protocol debugging disabled. All bots respond
   to AuthMe's `/register` and `/login` prompts by default and wait for confirmed
   login before doing work. To require manual registration for a role, set
   `BOT_BANKER_AUTHME_REGISTER=false` or `BOT_SUPERVISOR_AUTHME_REGISTER=false`.
4. To enroll couriers, configure `courierKeys` as a map from key ID to the
   path of an RSA private PEM file outside the repo. Configure A with the
   matching ID and Base64 DER public key (X.509 SubjectPublicKeyInfo). B
   decrypts the registration credential with the task UUID as the OAEP
   label and encrypts it again at rest. A drain stops new assignments and
   preserves accepted work. Couriers may register with AuthMe on first join.
5. Build and run:

   ```sh
   npm ci
   npm run build
   node --env-file=.env build/libs/dist/main.js
   ```

   Node 24 LTS is recommended. Alternatively build with
   `docker build -f Dockerfile.service-b -t mineberries-b .` and run with
    the bot config and keys mounted read-only and the environment supplied
    at runtime.

### Bots join but then disconnect

Paper's `joined the game` message is not AuthMe login confirmation. B won't
move, open a chest, or handle a payment until AuthMe confirms login. In B's
logs, look for `game_authentication_blocked`:

| Reason | Check |
| --- | --- |
| `registration_required` | AuthMe requires registration. Remove an explicit `false` registration override if self-registration is permitted, or stop B while you register that account manually. |
| `registration_rejected` / `manual_authentication_required` | AuthMe disallows the registration or requires a manual step. Use your normal account provisioning process; B does not bypass registration limits, CAPTCHA or 2FA. |
| `registration_password_contains_nickname` / `registration_password_policy` | AuthMe rejected the password during registration. Use a compliant password that does not contain the nickname. Recreate B after updating banker or supervisor credentials. An already enrolled courier with an unusable credential can be drained and replaced with a new dedicated nickname. B stops retrying the rejected password. |
| `password_rejected` | Check the role's configured AuthMe password locally. It is not the platform session password. |
| `login_prompt_not_observed` / `server_dialog_only` | Check that AuthMe is installed, enabled, and emits supported chat prompts for the bot account. B does not treat spawning or receiving a dialog as authentication. |
| `registration_confirmation_not_observed` / `login_confirmation_not_observed` | B submitted the indicated AuthMe command but did not see a supported positive reply. Check the AuthMe messages and account state. |
| `server_kick` / `client_error` | Compare with the server's disconnect log at the same time. B logs only the category, never the raw message or command. |

Vanilla spawn protection does not affect the AuthMe handshake. For the test
stand, use `docker compose --env-file .env.test -f docker-compose.test.yml logs --tail=100 b`.

## Minecraft fixtures

Use an operator-controlled area where the actual **non-OP** role accounts have
ordinary access. Avoid protected spawn and QuickShop-Hikari shop chests. Use
vanilla, unnamed chests. For stock, resupply and quarantine, attach exactly one
wall sign to the chest (one per double chest) with these two lines on the front:

| First line | Second line | Purpose |
| --- | --- | --- |
| `[Mineberries]` | `STOCK` | Count for inventory and load for outbound work. |
| `[Mineberries]` | `RESUPPLY` | Spares: portable Ender Chests, usable Silk Touch pickaxes and food. |
| `[Mineberries]` | `QUARANTINE` | Unsupported/excess items that are not saleable. |

Put resupply near the entrance so the courier can see its chunk. Idle couriers
look for the sign in loaded chunks and go to a configured warehouse entrance
when they need supplies. They take at most their shortfall and are not ready
for new work below the kit threshold. The supervisor walks missing chunks on a
full scan; unavailable chunks and ambiguous labels fail the scan rather than
being treated as empty. Recheck signs and layouts at the moment of use. Do not
edit fixtures while a scan or transfer is in progress.

On Paper 1.21.11, B matches the vanilla collision-box width in its local
simulation to avoid [getting stuck at a one-block step](https://github.com/PrismarineJS/mineflayer/issues/3911).
This does not change any server attributes. Walking paths never dig or build;
provide a route an ordinary player can walk or jump.

Reserve an **unlabelled, single-chest locker area** inside each warehouse.
Keep lockers exclusive to their leases and do not add hoppers or use shop
chests. Players enter exact single-chest block coordinates without staff approval.
Use regular chests and give the participating player and ordinary courier
the necessary in-game access. Do not give couriers access to privileged
storage on behalf of arbitrary players. Managed `STOCK` can be a P2P
destination but is not available for arbitrary withdrawal via player orders.
`RESUPPLY`, `QUARANTINE`, and warehouse parcel lockers are not player handoffs.

Warehouses can specify nearby permanent `fixed` Ender Chests and temporary
`pads`. Elsewhere B can use a nearby fixed chest or attempt temporary
placement in empty space above solid ground. The server must permit
placement and reclaim using normal client actions. The courier checks
access **on arrival**, not at the far endpoint before pickup. It verifies
stowage and withdrawal using fresh
inventory windows, and does not dig except to reclaim its own, positively
identified temporary placement. Recover cargo under the same account. A
chest left behind after an interrupted placement/reclaim may need operator
cleanup; it does not imply that the parcel was lost.

## Current delivery behavior

- **One trip and one world.** Cargo must fit the courier and 27 Ender Chest slots.
  A rejects oversize declarations before payment. Unreachable or inaccessible
  pickup leaves cargo untouched. Blocked drop-off reports `BLOCKED1` before
  return; only proof at the original pickup can establish `RETURNED`. If
  recovery cannot establish custody, B reports `UNRESOLVED` and retains the fence.
- **Reusable warehouse lockers.** Each v2 reservation has a fresh generation.
  Verified empty release frees the coordinate without deleting its evidence.
  Stale load/unload/transport tasks cannot reach a new lease at that point.
  Drain legacy work before upgrading A and B together; legacy leases are single-use.
- **Verified buyout at pickup.** B verifies the complete P2W declaration and
  takes only that amount. It commits `PICKUP2` with the custody checkpoint;
  A authorizes one buyout at the quoted price. Supervisor unload separately
  reports stocked, quarantined and remaining items. Unknown or returned
  purchased cargo needs review, not a duplicate payment.
- **Payment observation is opt-in.** AuthMe-confirmed login plus a ready
  session is required. The banker stays connected and parses the observed
  English GemsEconomy notice templates. Set `trustLivePaymentTimestamps`
  only after accepting that `paidAt` is the UTC receipt **observation** time;
  GemsEconomy does not provide a transaction ID or timestamp to the client.
  Keep clocks synchronized. Grant the normal payer and outgoing banker the
  appropriate GemsEconomy pay permissions, including
  `gemseconomy.command.pay.blockcoins` where applicable. An offline transfer
  can credit the wallet without replaying a notice. An unresolved collection,
  unexpected receipt or uncertain payout is fenced; never replay `/gpay`
  or infer a payer from a balance difference.

Use the A incident workflow and inspect restricted B records (`b_task`,
`b_action`, `b_locker`, `b_courier`, `b_collection`, `b_unmatched_receipt`)
for reconciliation. Preserve the original task and its evidence. Successful
task UUIDs and confirmed event versions remain recorded so broker redeliveries
cannot repeat game actions. There is no automatic removal of unresolved fences.
The loopback `GET /health` (`BOT_HEALTH_PORT`, default `8091`) reports B's role
readiness and queue counts without exposing evidence or keys.

## Verification

```sh
npm test
BOT_TEST_INTEGRATION=1 npm run test:b:integration
```

The second command uses real PostgreSQL and RabbitMQ, with a generated test
schema and generated queues in the configured bot DB/vhost. It accepts the
`BOT_DB_*` and `BOT_RABBITMQ_*` endpoint/credential environment variables and
defaults to the local dev stack. It does not use the Minecraft server or A's
queues. The tests check both wire versions, verified custody and returns,
generation reuse, and restart/redelivery. Before enabling live orders, exercise the
signed warehouse and portable-chest cycle as non-OP on the target server,
test a normal payer paying the banker, then run all enabled routes through
A and B together. Load and tracking performance must be measured on the actual
deployment.
