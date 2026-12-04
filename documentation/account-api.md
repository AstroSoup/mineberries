# Service A account API

The OpenAPI document is served at `/v3/api-docs` (JSON) and `/v3/api-docs.yaml`.
Use an HTTPS same-origin deployment. Service A is the account authority; the
banker only delivers challenge codes using the existing RabbitMQ contract.

1. `GET /auth/csrf` sets `__Host-mineberries_csrf`. For every write, send the
   cookie and echo its value in `X-CSRF-Token`. After login, registration,
   logout, password change, or account deletion, obtain a fresh CSRF cookie
   before the next write.
2. `POST /auth/session` accepts `{nickname, password}` and returns session
   metadata. The `__Host-mineberries_session` cookie is Secure, HttpOnly,
   SameSite=Strict, host-only, and backed by a revocable database session.
   The token is not returned in JSON; its SHA-256 digest is stored in PostgreSQL.
   Login does not send an OTP. Inspect the current session with `GET /auth/session`
   and revoke it with `DELETE /auth/session`.
3. `POST /auth/challenges` takes an `action` and the fields below. A successful
   request returns `201` and a `Location` for that challenge.

| Action | Fields | Delivery recipient |
| --- | --- | --- |
| `REGISTER` | `nickname`, `password` | Requested nickname |
| `CHANGE_NICKNAME` | `nickname` | Current nickname first; then the requested nickname if it is a different game identity |
| `CHANGE_PASSWORD` | `password` | Current nickname |
| `DELETE_ACCOUNT` | none | Current nickname |

Registration is bound to the initiating browser's CSRF cookie; account
challenges are bound to the signed-in account and its credential revision.
Each action is immutable after creation. Account operations check the owner's
current session, active/unblocked status and `profile.edit_own` or
`profile.delete_own` permission. New registrations receive `ACCOUNT_SELF_SERVICE`,
`BUYER`, and `SELLER`; registration never grants an administrative role.

`GET /auth/challenges/{id}` reports status and delivery status without secrets.
`expiresAt` is the current code's deadline; `challengeExpiresAt` is the fixed
deadline for the saved request. `EXPIRED` means the code expired;
`CHALLENGE_EXPIRED` means the request can no longer be resumed.

`POST /auth/challenges/{id}/resend` replaces the code (even after code expiry or
exhaustion), preserves the requested change, and resets the attempt count.
It does not extend the challenge deadline. Less than two minutes before the
deadline, resend returns `410 challenge_resend_window_closed` rather than
issuing a shorter-lived code. At the deadline, both resend and confirmation
return `410 challenge_expired`. A fresh request does not need to wait for the
previous challenge to expire. The case-insensitive per-recipient cooldown
covers both resends and fresh challenges; a cooldown response is `429` with
`Retry-After`.

`POST /auth/challenges/{id}/confirm` accepts `code` as a JSON string containing
exactly six ASCII digits. The window ends at `expiresAt`, regardless of delivery
status. An accepted code is consumed in the same transaction as the change.
Registration returns `200` and a new session; other confirmations return
`204` when complete. A rename to a different case-insensitive nickname returns
`202` after the first code with `proof: "NEW_NICKNAME"` on the same challenge.
No profile change has occurred yet: enter the new code at the same confirm
route. The first code has been consumed and the second has its own two-minute
window. Case-only renames prove the current identity with one code.
Pre-upgrade pending renames are stale and must be started again.
Password changes and account deletion revoke all sessions. Account
deletion is soft deletion to preserve business references; the nickname is
available for reuse and the deleted account no longer has a usable password or
picture. Expired, stale, and already consumed challenges return `410`.

Deletion checks for unresolved obligations when issuing or resending its code,
and again before applying a valid confirmation. A blocked request returns
`409 unresolved_obligations` with an `obligations` array containing only
categories, not sensitive details:

| Category | Blocks deletion while |
| --- | --- |
| `active_orders` | An order involving the buyer or seller is not completed or cancelled. |
| `active_deliveries` | A courier task for one of those orders is assigned, accepted, or picked up. |
| `cargo_recovery` | An incident for one of those orders is open or recovering. |
| `frozen_payments` | A payment by the account or for one of its orders has not been released or refunded. |
| `unreconciled_collection` | A collection is still pending, its outcome is uncertain, or an out-of-window transfer needs review. |
| `open_disputes` | A dispute opened by the account or for one of its orders is open or in review. |
| `unpaid_payouts` | A seller payout is pending or failed without settlement. |
| `pending_compensation` | Compensation owed to the account is pending. |
| `unsold_stock` | Stock from the seller's lot remains unsold. |

The check does not change order, payment, or dispute state. A blocked
confirmation does not consume the code or revoke the session. Any workflow
that opens or reopens obligations must lock the affected accounts in a
consistent order and recheck that they are active before writing, using the
same account-row lock as deletion.

`PUT /account/avatar` writes a PNG or JPEG as the raw request body without an
OTP. Both the upload and normalized file must fit within 2 MiB; each side is
limited to 1024 pixels. Service A stores the image file (not an externally
supplied URL or storage key) in PostgreSQL. Read or clear it with `GET` or
`DELETE` on the same resource. Reads require `profile.view_own` and writes
require `profile.edit_own`.

## Configuration and operations

| Property | Default |
| --- | --- |
| `mineberries.auth.session-lifetime` | `24h` |
| `mineberries.auth.challenge-lifetime` | `1h` from creation (minimum `2m`) |
| `mineberries.auth.resend-cooldown` | `30s` |
| `mineberries.auth.attempt-limit` | `5` per issued code |
| `mineberries.auth.otp-key` | Required Base64 secret of at least 32 bytes; retain across restarts |
| `mineberries.auth.cleanup.cron` | Every minute in UTC; set to `-` to disable the cleanup job, not expiry checks |

Challenge deadlines are stored at creation (a two-step rename has at least two
code windows plus the configured cooldown). A configuration change only
affects new challenges. Upgrade migration `09-challenge-lifetime.sql` applies
the default to existing challenges without shortening an already issued code.
The cleanup job clears the pending password hash and OTP verifiers from
expired, unconfirmed challenges in batches. It leaves challenge and delivery
metadata and task IDs intact. The code deadline is also saved on the delivery
record, so evidence of code issuance and its deadline survives independent
task/outbox retention.

Passwords use salted PBKDF2. There are no real legacy accounts to enroll;
draft fixture placeholders cannot be used to log in and fresh deployments do
not seed them. The irreversible challenge verifier is keyed separately.
Rotating that key invalidates outstanding codes; a resend can issue a valid
replacement while the challenge is still open.

The wire contract carries the code verbatim. Restrict access to RabbitMQ
(including its management UI and dead-letter queues), the database, and their
backups: the existing task and outbox infrastructure persists the wire payload.
Do not capture cookies, CSRF headers, request bodies, or SQL bind values in
proxies, tracing, or database logging. Never put credentials or codes in URLs.

## Service A code layout

The `auth` module is split into `api` (MVC and OpenAPI), `security` (cookies,
CSRF, and request authentication), `service` (account workflows and delivery
continuation), `model`, `config`, and `persistence` (JPA entities and repositories).
Liquibase still owns the schema. Auth repositories use native JPA queries for
PostgreSQL recipient locks, partial-index conflict handling, and the shared
role catalog. Auth writes and the existing messaging repositories use the same
database transaction.

## Deployment and open items

- Live OTP delivery requires a Service B consumer for `banker.send_verification_code`.
  This repository's Service A tests hand-publish peer events; Service A does
  not simulate delivery in production.
- This API does not settle blocked obligations; role administration is a separate resource.
  The business schema models refund completion as the `FROZEN` to `REFUNDED`
  transition; this API does not simulate refunds or add a new refund state.
- Hard deletion of retained, non-secret challenge history and retention of
  messaging payloads remain separate from the challenge expiry policy.
