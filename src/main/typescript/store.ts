import { createCipheriv, createDecipheriv, randomBytes } from "node:crypto";
import pg, { type PoolClient, type PoolConfig } from "pg";
import { pointKey, verifyEvent, type Cancel, type Disposition, type EventType, type ItemAmount, type Point, type Task, type TaskEvent } from "./wire.js";
import { Busy, Cancelled, now, Refusal } from "./util.js";

const schema = `
CREATE TABLE IF NOT EXISTS b_schema_version (
  singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton), version integer NOT NULL
);
CREATE TABLE IF NOT EXISTS b_task (
  id uuid PRIMARY KEY, seq bigint GENERATED ALWAYS AS IDENTITY, type text NOT NULL, body bytea,
  state text NOT NULL DEFAULT 'queued' CHECK (state IN ('queued', 'running', 'terminal')),
  next_at timestamptz NOT NULL DEFAULT now(), bot text, version integer NOT NULL DEFAULT 0,
  checkpoint jsonb, updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS b_tasks_runnable ON b_task (next_at, seq) WHERE state = 'queued';
CREATE UNIQUE INDEX IF NOT EXISTS b_one_assignment ON b_task (lower(bot)) WHERE bot IS NOT NULL AND state <> 'terminal';
CREATE TABLE IF NOT EXISTS b_cancel (id uuid PRIMARY KEY, received_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE IF NOT EXISTS b_event (
  task_id uuid NOT NULL REFERENCES b_task(id), version integer NOT NULL, body jsonb NOT NULL,
  sent_at timestamptz, seq bigint GENERATED ALWAYS AS IDENTITY, PRIMARY KEY (task_id, version)
);
CREATE INDEX IF NOT EXISTS b_events_unsent ON b_event (task_id, version) WHERE sent_at IS NULL;
CREATE TABLE IF NOT EXISTS b_action (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, task_id uuid NOT NULL REFERENCES b_task(id),
  kind text NOT NULL, detail jsonb NOT NULL, started_at timestamptz NOT NULL DEFAULT now(),
  evidence jsonb, observed_at timestamptz
);
CREATE INDEX IF NOT EXISTS b_action_task ON b_action (task_id);
CREATE TABLE IF NOT EXISTS b_courier (
  key text PRIMARY KEY, nickname text NOT NULL, password bytea NOT NULL,
  draining boolean NOT NULL DEFAULT false, fenced boolean NOT NULL DEFAULT false
);
CREATE TABLE IF NOT EXISTS b_resupply (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, courier_key text NOT NULL REFERENCES b_courier(key),
  point jsonb NOT NULL, started_at timestamptz NOT NULL DEFAULT now(), verified_at timestamptz
);
CREATE TABLE IF NOT EXISTS b_locker (
  id uuid PRIMARY KEY REFERENCES b_task(id), warehouse_id bigint NOT NULL,
  point_key text NOT NULL, point jsonb NOT NULL,
  phase text NOT NULL DEFAULT 'reserved' CHECK (phase IN ('reserved','loading','loaded','unloading','unloaded','released')),
  operation_id uuid, manifest jsonb, transport_id uuid, transport_side text, order_id bigint,
  disposition text, reusable boolean NOT NULL DEFAULT false
);
CREATE TABLE IF NOT EXISTS b_handoff (
  point_key text PRIMARY KEY, task_id uuid NOT NULL REFERENCES b_task(id)
);
CREATE TABLE IF NOT EXISTS b_collection (
  payer text PRIMARY KEY, task_id uuid, observed_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS b_unmatched_receipt (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, payer text NOT NULL,
  cents bigint NOT NULL, observed_at timestamptz NOT NULL
);
`;

interface TaskRow {
  id: string;
  body: Buffer;
  bot: string | null;
  checkpoint: unknown;
  cancelled: boolean;
}
export interface Work { task: Task; bot: string | null; checkpoint: unknown; cancelled: boolean }
export interface CourierRow { nickname: string; draining: boolean; fenced: boolean; assigned: boolean }
type LockerPhase = "reserved" | "loading" | "loaded" | "unloading" | "unloaded" | "released";
export interface Locker {
  id: string; warehouseId: number; point: Point; phase: LockerPhase;
  operationId: string | null; transportId: string | null; transportSide: "pickup" | "dropoff" | null;
  manifest: ItemAmount[] | null; orderId: number | null; disposition: Disposition | null; reusable: boolean;
}
type LockerRow = {
  id: string; warehouse_id: string; point: Point; phase: LockerPhase; operation_id: string | null;
  transport_id: string | null; transport_side: Locker["transportSide"]; manifest: ItemAmount[] | null;
  order_id: string | null; disposition: Disposition | null; reusable: boolean;
};
function locker(row?: LockerRow): Locker | undefined {
  return row && {
    id: row.id, warehouseId: Number(row.warehouse_id), point: row.point, phase: row.phase,
    operationId: row.operation_id, transportId: row.transport_id, transportSide: row.transport_side,
    orderId: row.order_id === null ? null : Number(row.order_id), manifest: row.manifest, disposition: row.disposition, reusable: row.reusable,
  };
}

export class SecretBox {
  constructor(private readonly key: Buffer) {}

  seal(label: string, value: string): Buffer {
    const iv = randomBytes(12);
    const cipher = createCipheriv("aes-256-gcm", this.key, iv).setAAD(Buffer.from(label));
    const cipherText = Buffer.concat([cipher.update(value, "utf8"), cipher.final()]);
    return Buffer.concat([iv, cipher.getAuthTag(), cipherText]);
  }

  open(label: string, secret: Buffer): string {
    const decipher = createDecipheriv("aes-256-gcm", this.key, secret.subarray(0, 12))
      .setAAD(Buffer.from(label)).setAuthTag(secret.subarray(12, 28));
    return Buffer.concat([decipher.update(secret.subarray(28)), decipher.final()]).toString("utf8");
  }
}

export class Store {
  private readonly pool: pg.Pool;
  private owner?: PoolClient;
  private readonly secrets: SecretBox;

  constructor(config: PoolConfig, key: Buffer, private readonly lostOwner: () => void) {
    this.pool = new pg.Pool({ max: 8, ...config });
    this.pool.on("error", () => { /* Idle connections are replaced by pg. */ });
    this.secrets = new SecretBox(key);
  }

  async open(): Promise<void> {
    const owner = await this.pool.connect();
    try {
      if (!(await owner.query<{ acquired: boolean }>(
        "SELECT pg_try_advisory_lock(829665373, 2) AS acquired",
      )).rows[0]?.acquired) throw new Refusal("Service B is already running against this database");
      await owner.query("BEGIN");
      await owner.query(schema);
      await owner.query("INSERT INTO b_schema_version (version) VALUES (1) ON CONFLICT DO NOTHING");
      const version = (await owner.query<{ version: number }>("SELECT version FROM b_schema_version")).rows[0]?.version;
      if (version !== 1 && version !== 2) throw new Refusal("Unsupported Service B database schema version");
      if (version === 1) {
        await owner.query(`
          ALTER TABLE b_event ADD COLUMN IF NOT EXISTS seq bigint GENERATED ALWAYS AS IDENTITY;
          ALTER TABLE b_locker ADD COLUMN IF NOT EXISTS reusable boolean NOT NULL DEFAULT false;
          ALTER TABLE b_locker DROP CONSTRAINT IF EXISTS b_locker_point_key_key;
          CREATE UNIQUE INDEX b_exclusive_locker ON b_locker (point_key) WHERE phase <> 'released' OR NOT reusable;
          CREATE INDEX b_unsent_sequence ON b_event (seq) WHERE sent_at IS NULL;
          UPDATE b_schema_version SET version = 2;
        `);
      }
      // These are not automatically replayable: each role inspects its durable action history.
      await owner.query("UPDATE b_task SET state = 'queued', next_at = now() WHERE state = 'running'");
      await owner.query("COMMIT");
      owner.on("error", this.lostOwner);
      owner.on("end", this.lostOwner);
      this.owner = owner;
    } catch (error) {
      owner.release(true);
      throw error;
    }
  }

  async close(): Promise<void> {
    this.owner?.off("error", this.lostOwner);
    this.owner?.off("end", this.lostOwner);
    this.owner?.release(true);
    await this.pool.end();
  }

  private async transaction<T>(fn: (client: PoolClient) => Promise<T>): Promise<T> {
    const conn = await this.pool.connect();
    try {
      await conn.query("BEGIN");
      const result = await fn(conn);
      await conn.query("COMMIT");
      return result;
    } catch (error) {
      await conn.query("ROLLBACK").catch(() => {});
      throw error;
    } finally { conn.release(); }
  }

  async ingest(message: Task | Cancel): Promise<void> {
    if (message.kind === "cancel") {
      await this.transaction(async db => {
        await db.query("SELECT id FROM b_task WHERE id = $1 FOR UPDATE", [message.messageId]);
        await db.query("INSERT INTO b_cancel (id) VALUES ($1) ON CONFLICT DO NOTHING", [message.messageId]);
        await db.query("UPDATE b_task SET next_at = now() WHERE id = $1 AND state = 'queued'", [message.messageId]);
      });
    } else {
      const body = this.secrets.seal(`task:${message.messageId}`, JSON.stringify(message));
      await this.pool.query("INSERT INTO b_task (id, type, body) VALUES ($1, $2, $3) ON CONFLICT DO NOTHING",
        [message.messageId, message.type, body]);
    }
  }

  async pending(): Promise<Work[]> {
    const { rows } = await this.pool.query<TaskRow>(`
      SELECT t.id, t.body, t.bot, t.checkpoint, c.id IS NOT NULL AS cancelled
      FROM (
        SELECT *, row_number() OVER (PARTITION BY type ORDER BY next_at, seq) AS rank
        FROM b_task WHERE state = 'queued' AND next_at <= now()
      ) t LEFT JOIN b_cancel c ON c.id = t.id
      WHERE t.rank <= 32 ORDER BY cancelled DESC, t.seq`);
    return rows.map(row => ({
      task: JSON.parse(this.secrets.open(`task:${row.id}`, row.body)) as Task,
      bot: row.bot, checkpoint: row.checkpoint, cancelled: row.cancelled,
    }));
  }

  async claim(id: string): Promise<boolean> {
    return (await this.pool.query(
      "UPDATE b_task SET state = 'running', updated_at = now() WHERE id = $1 AND state = 'queued'", [id],
    )).rowCount === 1;
  }

  async postpone(id: string, ms: number): Promise<void> {
    await this.pool.query(`UPDATE b_task SET state = 'queued', next_at = now() + ($2::int * interval '1 ms')
      WHERE id = $1 AND state <> 'terminal'`, [id, ms]);
  }

  async cancelled(id: string): Promise<boolean> {
    return (await this.pool.query("SELECT 1 FROM b_cancel WHERE id = $1", [id])).rowCount === 1;
  }

  async checkpoint(id: string, value: object): Promise<void> {
    const result = await this.pool.query("UPDATE b_task SET checkpoint = $2::jsonb, updated_at = now() WHERE id = $1 AND state = 'running'",
      [id, JSON.stringify(value)]);
    if (!result.rowCount) throw new Error("Checkpoint without a running task");
  }

  async intent(id: string, kind: string, detail: object, recovery = false): Promise<string> {
    return this.transaction(async db => {
      const active = await db.query("SELECT id FROM b_task WHERE id = $1 AND state = 'running' FOR UPDATE", [id]);
      if (!active.rowCount) throw new Error("Game intent without a running task");
      if (!recovery && (await db.query("SELECT 1 FROM b_cancel WHERE id = $1", [id])).rowCount) throw new Cancelled();
      return (await db.query<{ id: string }>(
        "INSERT INTO b_action (task_id, kind, detail) VALUES ($1, $2, $3::jsonb) RETURNING id", [id, kind, JSON.stringify(detail)],
      )).rows[0]!.id;
    });
  }

  async observe(id: string, evidence: object, advance?: {
    taskId: string; checkpoint: object; progress?: { type: Task["type"]; payload: object };
  }): Promise<void> {
    if (advance) {
      await this.transaction(async db => {
        const moved = await db.query(`UPDATE b_action SET evidence = $3::jsonb, observed_at = now()
          WHERE id = $1 AND task_id = $2 AND observed_at IS NULL`, [id, advance.taskId, JSON.stringify(evidence)]);
        const saved = await db.query<{ version: number }>(`UPDATE b_task SET checkpoint = $2::jsonb, updated_at = now(), version = version + $3
          WHERE id = $1 AND state = 'running' RETURNING version`, [advance.taskId, JSON.stringify(advance.checkpoint), advance.progress ? 1 : 0]);
        if (!moved.rowCount || !saved.rowCount) throw new Error("Could not commit verified handoff");
        if (advance.progress) {
          const event: TaskEvent = { messageId: advance.taskId, version: saved.rows[0]!.version - 1, type: "PROGRESS",
            occurredAt: now(), payload: advance.progress.payload };
          verifyEvent(advance.progress.type, event);
          await db.query("INSERT INTO b_event (task_id, version, body) VALUES ($1, $2, $3::jsonb)",
            [event.messageId, event.version, JSON.stringify(event)]);
        }
      });
      return;
    }
    await this.pool.query("UPDATE b_action SET evidence = $2::jsonb, observed_at = now() WHERE id = $1 AND observed_at IS NULL",
      [id, JSON.stringify(evidence)]);
  }

  async acted(id: string): Promise<boolean> {
    return (await this.pool.query("SELECT 1 FROM b_action WHERE task_id = $1 LIMIT 1", [id])).rowCount === 1;
  }

  async actionEvidence<T>(id: string, kind: string): Promise<{ evidence: T | null } | undefined> {
    return (await this.pool.query<{ evidence: T | null }>(
      "SELECT evidence FROM b_action WHERE task_id = $1 AND kind = $2 ORDER BY id DESC LIMIT 1", [id, kind],
    )).rows[0];
  }

  async actionIntent<T>(id: string, kind: string): Promise<{ id: string; detail: T } | undefined> {
    return (await this.pool.query<{ id: string; detail: T }>(`
      SELECT id, detail FROM b_action WHERE task_id = $1 AND kind = $2 AND observed_at IS NULL
       ORDER BY id DESC LIMIT 1`, [id, kind])).rows[0];
  }

  async emit(task: Task, type: EventType, payload: object, options: {
    assign?: string; disposition?: Disposition; releaseCollection?: string;
    locker?: { id: string; phase: "loaded" | "unloaded"; manifest: ItemAmount[] };
  } = {}): Promise<void> {
    await this.transaction(async db => {
      const { rows: [row] } = await db.query<{ state: string; version: number; bot: string | null }>(
        "SELECT state, version, bot FROM b_task WHERE id = $1 FOR UPDATE", [task.messageId],
      );
      if (!row || row.state === "terminal") return;
      if (row.state !== "running") throw new Error("Event without a running task");
      if (options.assign !== undefined) {
        if (row.bot || row.version !== 0) throw new Error("Courier is already assigned");
        if ((await db.query("SELECT 1 FROM b_cancel WHERE id = $1", [task.messageId])).rowCount) throw new Cancelled();
      }
      if (type === "ACCEPTED" && row.version !== 0) return;
      const event: TaskEvent = { messageId: task.messageId, version: row.version, type, occurredAt: now(), payload };
      verifyEvent(task.type, event);
      const terminal = type === "COMPLETED" || type === "FAILED" || type === "CANCELED";
      if (options.disposition) {
        await db.query("UPDATE b_locker SET disposition = $2 WHERE transport_id = $1", [task.messageId, options.disposition]);
      }
      if (options.releaseCollection) {
        const cleared = await db.query("DELETE FROM b_collection WHERE payer = $1 AND task_id = $2",
          [options.releaseCollection, task.messageId]);
        if (!cleared.rowCount) throw new Refusal("Payment evidence is not tied to an active, unambiguous collection");
      }
      if (options.locker) {
        const { id, phase, manifest } = options.locker;
        const update = await db.query(`UPDATE b_locker SET phase = $3, manifest = $4::jsonb
          WHERE id = $1 AND operation_id = $2 AND phase IN ('loading', 'unloading')`,
        [id, task.messageId, phase, JSON.stringify(manifest)]);
        if (!update.rowCount) throw new Error("Verified warehouse work lost its locker");
      }
      if (terminal && options.disposition !== "UNRESOLVED") {
        await db.query("DELETE FROM b_handoff WHERE task_id = $1", [task.messageId]);
      }
      await db.query("INSERT INTO b_event (task_id, version, body) VALUES ($1, $2, $3::jsonb)",
        [task.messageId, row.version, JSON.stringify(event)]);
      await db.query(`UPDATE b_task SET version = version + 1, state = $2, bot = COALESCE($3, bot),
        body = CASE WHEN $2 = 'terminal' THEN NULL ELSE body END,
        updated_at = now() WHERE id = $1`,
      [task.messageId, terminal ? "terminal" : "running", options.assign ?? null]);
    });
  }

  async unsent(): Promise<TaskEvent[]> {
    const { rows } = await this.pool.query<{ body: TaskEvent }>(`
      SELECT body FROM b_event WHERE sent_at IS NULL ORDER BY seq LIMIT 50`);
    return rows.map(row => row.body);
  }

  async health(): Promise<{ oldestQueuedSeconds: number; unsentEvents: number; unmatchedReceipts: number }> {
    const { rows: [row] } = await this.pool.query<{
      oldestQueuedSeconds: number; unsentEvents: number; unmatchedReceipts: number;
    }>(`SELECT
      COALESCE(GREATEST(0, EXTRACT(EPOCH FROM now() - (SELECT min(updated_at) FROM b_task WHERE state = 'queued'))), 0)::float8
        AS "oldestQueuedSeconds",
      (SELECT count(*) FROM b_event WHERE sent_at IS NULL)::int AS "unsentEvents",
      (SELECT count(*) FROM b_collection WHERE task_id IS NULL)::int AS "unmatchedReceipts"`);
    return row!;
  }

  async sent(event: TaskEvent): Promise<void> {
    await this.pool.query("UPDATE b_event SET sent_at = now() WHERE task_id = $1 AND version = $2",
      [event.messageId, event.version]);
  }

  async couriers(): Promise<CourierRow[]> {
    return (await this.pool.query<CourierRow>(`SELECT nickname, draining, fenced,
      EXISTS(SELECT 1 FROM b_task WHERE lower(bot) = c.key AND state <> 'terminal') AS assigned
      FROM b_courier c ORDER BY key`)).rows;
  }

  async register(nickname: string, password: string): Promise<void> {
    const key = nickname.toLowerCase();
    const result = await this.pool.query(`INSERT INTO b_courier (key, nickname, password) VALUES ($1, $2, $3)
      ON CONFLICT (key) DO UPDATE SET password = EXCLUDED.password, draining = false
      WHERE b_courier.nickname = EXCLUDED.nickname AND NOT EXISTS (
        SELECT 1 FROM b_task WHERE lower(bot) = $1 AND state <> 'terminal'
      )`, [key, nickname, this.secrets.seal(`courier:${key}`, password)]);
    if (!result.rowCount) throw new Refusal("Courier identity conflicts with an existing registration or assignment");
  }

  async courierPassword(nickname: string): Promise<string> {
    const key = nickname.toLowerCase();
    const row = (await this.pool.query<{ password: Buffer }>("SELECT password FROM b_courier WHERE key = $1", [key])).rows[0];
    if (!row) throw new Refusal("Courier is not registered");
    return this.secrets.open(`courier:${key}`, row.password);
  }

  async drain(nickname: string): Promise<void> {
    const result = await this.pool.query("UPDATE b_courier SET draining = true WHERE key = $1", [nickname.toLowerCase()]);
    if (!result.rowCount) throw new Refusal("Courier is not registered");
  }

  async fence(nickname: string): Promise<void> {
    await this.pool.query("UPDATE b_courier SET fenced = true WHERE key = $1", [nickname.toLowerCase()]);
  }

  async beginResupply(nickname: string, point: Point): Promise<string> {
    return this.transaction(async db => {
      const key = nickname.toLowerCase();
      if (!(await db.query(`UPDATE b_courier SET fenced = true WHERE key = $1 AND NOT draining AND NOT fenced
        AND NOT EXISTS(SELECT 1 FROM b_task WHERE lower(bot) = $1 AND state <> 'terminal')`, [key])).rowCount) {
        throw new Refusal("Courier is unavailable for resupply");
      }
      return (await db.query<{ id: string }>(
        "INSERT INTO b_resupply (courier_key, point) VALUES ($1, $2::jsonb) RETURNING id", [key, JSON.stringify(point)],
      )).rows[0]!.id;
    });
  }

  async finishResupply(id: string): Promise<void> {
    await this.transaction(async db => {
      const { rows: [row] } = await db.query<{ courier_key: string }>(
        "UPDATE b_resupply SET verified_at = now() WHERE id = $1 AND verified_at IS NULL RETURNING courier_key", [id],
      );
      if (row) await db.query("UPDATE b_courier SET fenced = false WHERE key = $1", [row.courier_key]);
    });
  }

  async leaseById(id: string): Promise<Locker | undefined> {
    return locker((await this.pool.query<LockerRow>("SELECT * FROM b_locker WHERE id = $1", [id])).rows[0]);
  }

  async leaseAt(point: Point): Promise<Locker | undefined> {
    return locker((await this.pool.query<LockerRow>(`SELECT * FROM b_locker
      WHERE point_key = $1 AND (phase <> 'released' OR NOT reusable)`, [pointKey(point)])).rows[0]);
  }

  async reserve(id: string, warehouse: number, point: Point, reusable = false): Promise<boolean> {
    return (await this.pool.query(`INSERT INTO b_locker (id, warehouse_id, point_key, point, reusable)
      VALUES ($1, $2, $3, $4::jsonb, $5) ON CONFLICT DO NOTHING`, [id, warehouse, pointKey(point), JSON.stringify(point), reusable])).rowCount === 1;
  }

  async holdHandoffs(taskId: string, points: readonly Point[]): Promise<void> {
    await this.transaction(async db => {
      for (const key of [...new Set(points.map(pointKey))].sort()) {
        if (!(await db.query(`INSERT INTO b_handoff (point_key, task_id) VALUES ($1, $2)
          ON CONFLICT (point_key) DO UPDATE SET task_id = EXCLUDED.task_id WHERE b_handoff.task_id = EXCLUDED.task_id`,
          [key, taskId])).rowCount) throw new Busy();
      }
    });
  }

  async release(id: string): Promise<boolean> {
    return (await this.pool.query(`UPDATE b_locker SET phase = 'released' WHERE id = $1
      AND phase IN ('reserved', 'loaded', 'unloaded', 'released')
      AND (transport_id IS NULL OR disposition IN ('DELIVERED', 'EMPTY_PICKUP', 'NOT_PICKED_UP', 'RETURNED', 'LOST'))
      AND (transport_side IS DISTINCT FROM 'dropoff' OR disposition IS DISTINCT FROM 'DELIVERED' OR phase IN ('unloaded','released'))`,
      [id])).rowCount === 1;
  }

  async beginLocker(id: string, taskId: string, kind: "loading" | "unloading"): Promise<boolean> {
    return (await this.pool.query(`UPDATE b_locker SET phase = $3, operation_id = $2 WHERE id = $1 AND (
      (phase = $3 AND operation_id = $2) OR
      ($3 = 'loading' AND phase = 'reserved' AND transport_id IS NULL) OR
      ($3 = 'unloading' AND (
        (phase = 'loaded' AND (transport_id IS NULL OR disposition IN ('RETURNED','NOT_PICKED_UP'))) OR
        (phase = 'reserved' AND transport_side = 'dropoff' AND disposition = 'DELIVERED' AND manifest IS NOT NULL)
      ))
    )`, [id, taskId, kind])).rowCount === 1;
  }

  async abortLocker(id: string, taskId: string, phase: "reserved" | "loaded"): Promise<void> {
    await this.pool.query(`UPDATE b_locker SET phase = $3, operation_id = NULL WHERE id = $1 AND operation_id = $2
      AND phase IN ('loading','unloading') AND NOT EXISTS (SELECT 1 FROM b_action WHERE task_id = $2)`,
    [id, taskId, phase]);
  }

  async bindLocker(id: string, taskId: string, orderId: number, side: "pickup" | "dropoff", manifest: ItemAmount[] | null): Promise<boolean> {
    return (await this.pool.query(`UPDATE b_locker SET transport_id = $2, order_id = $3, transport_side = $4,
      manifest = COALESCE($5::jsonb, manifest) WHERE id = $1 AND (
      (transport_id = $2 AND order_id = $3 AND transport_side = $4 AND disposition IS NULL)
      OR (transport_id IS NULL AND (($4 = 'pickup' AND phase = 'loaded') OR ($4 = 'dropoff' AND phase = 'reserved')))
    )`, [id, taskId, orderId, side, manifest === null ? null : JSON.stringify(manifest)])).rowCount === 1;
  }

  async beginCollection(payer: string, taskId: string): Promise<boolean> {
    return (await this.pool.query(`INSERT INTO b_collection (payer, task_id) VALUES ($1, $2)
      ON CONFLICT (payer) DO UPDATE SET task_id = EXCLUDED.task_id WHERE b_collection.task_id = EXCLUDED.task_id
       AND NOT EXISTS (SELECT 1 FROM b_action WHERE task_id = $2 AND kind = 'collect')`,
      [payer, taskId])).rowCount === 1;
  }

  async endCollection(payer: string, taskId: string): Promise<void> {
    await this.pool.query(`DELETE FROM b_collection WHERE payer = $1 AND task_id = $2
      AND NOT EXISTS (SELECT 1 FROM b_action WHERE task_id = $2 AND kind = 'collect')`, [payer, taskId]);
  }

  async pendingPayout(id: string): Promise<boolean> {
    return (await this.pool.query(`SELECT 1 FROM b_action WHERE task_id <> $1 AND kind = 'pay'
      AND observed_at IS NULL LIMIT 1`, [id])).rowCount === 1;
  }

  async supervisorFenced(): Promise<boolean> {
    return (await this.pool.query(`SELECT 1 FROM b_event e JOIN b_task t ON t.id = e.task_id
      WHERE t.type IN ('supervisor.load_courier_parcel','supervisor.unload_courier_parcel')
      AND e.body @> '{"type":"FAILED","payload":{"outcomeUnknown":true}}'::jsonb LIMIT 1`)).rowCount === 1;
  }

  async supervisorOccupied(otherThan: string): Promise<boolean> {
    return (await this.pool.query(`SELECT 1 FROM b_locker l JOIN b_task t ON t.id = l.operation_id
      WHERE l.phase IN ('loading', 'unloading') AND t.id <> $1 AND t.state <> 'terminal' LIMIT 1`,
    [otherThan])).rowCount === 1;
  }

  async unmatched(payer: string, cents: number, time: string): Promise<void> {
    await this.transaction(async db => {
      await db.query(`INSERT INTO b_collection (payer, task_id) VALUES ($1, NULL)
        ON CONFLICT (payer) DO UPDATE SET task_id = NULL, observed_at = now()`, [payer]);
      await db.query("INSERT INTO b_unmatched_receipt (payer, cents, observed_at) VALUES ($1, $2, $3)", [payer, cents, time]);
    });
  }
}
