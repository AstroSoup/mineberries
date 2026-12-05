# Local Minecraft delivery test stand

This stand runs Service A, Service B, PostgreSQL, RabbitMQ, HTTPS and a centralized
log collector locally. B connects to Paper 1.21.11 at `mc.astrosoup.ru` as an
ordinary client. The live acceptance test does not publish synthetic RabbitMQ
results or use Minecraft OP. Do not run the fixtures against a production database.

## Start

1. Install Docker with Compose, Node 22+ (24 LTS recommended) and OpenSSL.
   From the repository root run:

   ```sh
   node docker/test-stand/initialize.mjs
   ```

   This creates `.env.test`, private test keys and a localhost TLS certificate.
   It will not overwrite an existing stand. The local database credentials, API URL,
   key IDs and test prices have defaults. **Supply real test-server AuthMe passwords**
   for five distinct non-OP accounts: banker, supervisor, courier and two players.
   Change the nicknames in `.env.test` to match them. The platform test password is
   separate from the AuthMe passwords. Do not commit either the generated keys or
   external credentials.
   The test clients answer both `/register` and `/login` prompts by default.
   Remove any `BOT_BANKER_AUTHME_REGISTER=false` or `BOT_SUPERVISOR_AUTHME_REGISTER=false`
   overrides from an existing `.env.test` if you want the role to register itself.
   If AuthMe rejects registration, provision the account normally. See the
   [connection diagnostics](service-b.md#bots-join-but-then-disconnect).
2. Check these existing physical fixtures in the overworld:

   | Fixture | Block |
   | --- | --- |
   | Player chest | `(200, 63, -176)` |
   | Warehouse footprint corners | `(321, 63, -209)`, `(318, 63, -205)` |
   | Warehouse `STOCK` / P2P destination | `(321, 63, -209)` |
   | Unlabelled parcel locker | `(318, 63, -206)` |
   | `RESUPPLY` and `QUARANTINE` | `(321, 63, -207)` and `(321, 63, -205)` |
   | Nearby fixed Ender Chests | `(200, 63, -177)` and `(318, 63, -207)` |

   Warehouse signs have `[Mineberries]` on the first line and their role on
   the second. Put at least **128 ordinary stone** in `STOCK`, keep the parcel
   locker empty, and provide a portable Ender Chest and a usable Silk Touch pickaxe
   in `RESUPPLY`. Set `TEST_INITIAL_STONE` to the verified count. Make sure the
   ordinary test accounts can walk between the fixtures and open the required
   chests without OP. If the server moves a client back, check the route and
   access with a regular player before running the scenario. Both payers and the
   banker need GemsEconomy `gemseconomy.command.pay.blockcoins` and enough
   `BlockCoins` for their transfers. Do not use shop chests, hoppers or concurrent
   manual edits on these fixtures. B does not grant permissions or edit server files.
3. Build and start the stand, then seed the **local** platform accounts, catalog
   and warehouse ledger and enroll the courier through A:

   ```sh
   docker compose --env-file .env.test -f docker-compose.test.yml up --build -d --wait
   docker compose --env-file .env.test -f docker-compose.test.yml run --rm fixtures
   ```

   Check `https://localhost:8443/actuator/health` and
   `http://127.0.0.1:8091/health`. B should report the banker, supervisor,
   database and broker ready. Then confirm the courier is `ready` in
   `GET /admin/couriers`. The seed command does **not** give players currency or
   change Minecraft inventories. The collector can be read with
   `docker compose --env-file .env.test -f docker-compose.test.yml logs -f logs`.
   Inspect dead letters in the loopback RabbitMQ management UI (`15682` by
   default); do not copy message payloads into logs or reports.

For an infrastructure-only smoke run without AuthMe credentials, point B at an
unused loopback port. Do not seed a fake courier in a stand intended for live use.

```sh
BOT_MC_HOST=127.0.0.1 BOT_MC_PORT=1 BOT_BANKER_PASSWORD=smoke-only BOT_SUPERVISOR_PASSWORD=smoke-only \
  docker compose --env-file .env.test -f docker-compose.test.yml up --build -d --wait
```

B health should report database and broker up but return `503` while the two
game sessions are unavailable. Rerun `up` with the real settings for live work.

## Postman

Trust `.mineberries-test/localhost.crt` in Postman (custom CA certificates), and
import `https://localhost:8443/v3/api-docs` or send requests directly. If you
change `TEST_HTTPS_PORT`, keep `TEST_API_URL` in sync. Use the cookie jar for each
account. Before a write, `GET /auth/csrf` and send the
`__Host-mineberries_csrf` cookie value as `X-CSRF-Token`. Sign in with
`POST /auth/session`, `{"nickname":"<test player>","password":"<TEST_PLATFORM_PASSWORD>"}`,
and obtain a fresh CSRF token after login or account changes. OpenAPI documents
the other account, catalog, inventory, dispute and administration APIs.

Use the ID for `minecraft:stone` from `GET /catalog/items?query=Stone` and
the second player's `userId` from that player's `GET /auth/session`.
`POST /orders` needs a distinct `Idempotency-Key` per new order. Use the same key
and payload only when retrying that request. No chest requires per-order approval.

| Route | Request body (`ITEM` and `BUYER` are numeric IDs) | What to verify |
| --- | --- | --- |
| W2P | `{"type":"WAREHOUSE_TO_PLAYER","dropoff":{"world":"overworld","x":200,"y":63,"z":-176},"items":[{"itemId":ITEM,"quantity":128}]}` | Pay the exact amount in the banker’s Minecraft whisper. Wait for `DELIVERED` and count the 128 stone. Funds remain frozen until the buyer sends `PUT /orders/{id}/receipt`; there is no seller payout. |
| P2W | `{"type":"PLAYER_TO_WAREHOUSE","pickup":{"world":"overworld","x":200,"y":63,"z":-176},"items":[{"itemId":ITEM,"quantity":64}]}` | `goodsPrice` is the buyout quote; `totalPrice` is zero. B takes the declared 64 only if all are present, leaving 64 behind. A starts the one buyout at `PICKUP2`. Warehouse unload updates stock and cannot pay again. |
| P2P | `{"type":"PLAYER_TO_PLAYER","buyerId":BUYER,"pickup":{"world":"overworld","x":200,"y":63,"z":-176},"dropoff":{"world":"overworld","x":321,"y":63,"z":-209},"items":[{"itemId":ITEM,"quantity":64}],"sellerPrice":0.50}` | Sign in separately as the buyer. `PUT /orders/{id}/offer` with `{"accept":true}`, then pay the quote plus fee. Verify the 64 were added to the nonempty `STOCK` chest, then confirm receipt. The seller gets `0.50`, not the fee. The P2P deposit is not a warehouse purchase. |

Use `GET /orders/{id}` and its `/tracking` and `/payment` subresources to
inspect each stage. The seeded Stone prices are `0.02` to buy and `0.01` to sell
back per unit, so the P2W buyout in this scenario is `0.64` BlockCoins.
`GET /orders/{id}/events` is a participant-authenticated SSE feed of committed
status changes; send `Last-Event-ID` to resume it. Admin diagnostics are under
`/admin/orders/{id}/logistics`, `/admin/incidents` and `/admin/logs`. If money or
custody is uncertain, inspect the evidence. Do not repeat a payment or clear
durable records just to unstick the order.

## Live acceptance

Run this after preparing the stand, with both players logged out of any other
Minecraft clients. The test signs them in itself. It performs real transfers on
the test server, so run only against the designated fixtures.

```sh
npm ci
NODE_EXTRA_CA_CERTS=.mineberries-test/localhost.crt MB_LIVE_E2E=1 npm run test:live
```

[`three-orders.live.test.mjs`](../src/test/typescript/e2e/three-orders.live.test.mjs)
contains the full W2P → P2W → P2P scenario. It checks physical chest deltas,
observations returned through RabbitMQ, one buyout authorized before unloading,
and the two paid routes’ explicit receipts. It is opt-in and does not reset the
server on failure. After a complete run, the physical chest totals are restored;
the direct P2P deposit is not counted as sellable platform stock. Before repeating
the run, reconcile the isolated test ledger against a fresh physical count if
it no longer offers 128 stone. Do not reset an uncertain payment in order to rerun.

The normal A and B tests, Compose health, and an in-game readback are not a
substitute for a passing live run. Measure the coursework’s concurrency, latency
and refresh targets on Helios independently, including the 10 active orders,
50 simultaneous logins and 200-courier marker workload.
