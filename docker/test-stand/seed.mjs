import { pbkdf2Sync, randomBytes } from "node:crypto";
import pg from "pg";
import { required, TestApi } from "./client.mjs";

async function seed() {
  const database = required("APP_DB_NAME");
  const host = required("TEST_DB_HOST");
  if (host !== "postgres" || !database.endsWith("_local")) throw new Error("Fixture setup requires the isolated local Compose database");
  const count = Number(required("TEST_INITIAL_STONE"));
  if (!Number.isSafeInteger(count) || count < 128 || count > 1728) throw new Error("TEST_INITIAL_STONE must be 128–1728");
  const admin = required("TEST_ADMIN_NICKNAME");
  const participants = [required("TEST_PLAYER_NICKNAME"), required("TEST_BUYER_NICKNAME")];
  if (new Set([admin, ...participants].map(n => n.toLowerCase())).size !== 3) throw new Error("Use three separate platform accounts");
  const password = required("TEST_PLATFORM_PASSWORD");
  const db = new pg.Client({ host, database, user: required("APP_DB_USER"), password: required("APP_DB_PASSWORD") });
  await db.connect();
  try {
    await db.query("BEGIN");
    for (const nickname of [admin, ...participants]) {
      const salt = randomBytes(16);
      const derived = pbkdf2Sync(password, salt, 310_000, 32, "sha256");
      const hash = `{pbkdf2-v58}${Buffer.concat([salt, derived]).toString("hex")}`;
      await db.query(`INSERT INTO app_user(nickname, password_hash) VALUES ($1, $2)
        ON CONFLICT (lower(nickname)) WHERE deleted_at IS NULL DO NOTHING`, [nickname, hash]);
      const roles = nickname === admin ? ["ACCOUNT_SELF_SERVICE", "ADMIN"] : ["ACCOUNT_SELF_SERVICE", "BUYER", "SELLER"];
      await db.query(`INSERT INTO user_role(user_id, role_id)
        SELECT u.user_id,r.role_id FROM app_user u CROSS JOIN role r
        WHERE lower(u.nickname) = lower($1) AND u.status = 'ACTIVE' AND r.name = ANY($2::text[])
        ON CONFLICT DO NOTHING`, [nickname, roles]);
    }
    await db.query(`INSERT INTO category(name) VALUES ('Blocks') ON CONFLICT DO NOTHING`);
    await db.query(`INSERT INTO item(category_id, name, mc_material, sell_price, buyout_price, stack_size)
      SELECT category_id, 'Stone', 'minecraft:stone', 0.02, 0.01, 64 FROM category
      WHERE parent_id IS NULL AND name = 'Blocks' AND NOT EXISTS
        (SELECT 1 FROM item WHERE mc_material IN ('minecraft:stone', 'stone'))`);
    await db.query(`INSERT INTO point(world, x, y, z) VALUES ('overworld', 318, 63, -205) ON CONFLICT DO NOTHING`);
    await db.query(`INSERT INTO warehouse(warehouse_id, name, point_id, capacity)
      SELECT 1, 'Test warehouse', point_id, 27 FROM point WHERE (world, x, y, z) = ('overworld', 318, 63, -205)
      ON CONFLICT DO NOTHING`);
    // Correct the previous smoke fixture only if no order has ever reserved it.
    await db.query(`UPDATE warehouse w SET point_id = revised.point_id
      FROM point old, point revised
      WHERE w.warehouse_id = 1 AND w.name = 'Test warehouse' AND old.point_id = w.point_id
        AND (old.world, old.x, old.y, old.z) = ('overworld', 318, 63, -204)
        AND (revised.world, revised.x, revised.y, revised.z) = ('overworld', 318, 63, -205)
        AND NOT EXISTS (SELECT 1 FROM warehouse_reservation r WHERE r.warehouse_id = w.warehouse_id)`);
    const site = await db.query(`SELECT 1 FROM warehouse w JOIN point p USING (point_id)
      WHERE w.warehouse_id = 1 AND w.name = 'Test warehouse'
        AND (p.world, p.x, p.y, p.z) = ('overworld', 318, 63, -205)`);
    if (!site.rowCount) throw new Error("Warehouse #1 does not match the dedicated test fixture");
    await db.query("SELECT setval(pg_get_serial_sequence('warehouse', 'warehouse_id'), (SELECT max(warehouse_id) FROM warehouse))");
    await db.query(`INSERT INTO stock_item(warehouse_id, item_id, quantity, max_quantity)
      SELECT 1, item_id, $1, 2147483647 FROM item WHERE mc_material IN ('minecraft:stone', 'stone')
      ON CONFLICT DO NOTHING`, [count]);
    await db.query("COMMIT");
  } finally {
    await db.end();
  }

  const api = new TestApi(required("TEST_API_URL"));
  await api.login(admin, password);
  const courier = required("TEST_COURIER_NICKNAME");
  const known = (await api.request("/admin/couriers")).find(c => c.nickname.toLowerCase() === courier.toLowerCase());
  if (!known) await api.request("/admin/couriers", { method: "POST", status: 202,
    data: { nickname: courier, password: required("TEST_COURIER_PASSWORD") } });
  console.log("Local platform fixtures are ready; check the courier registry and B health before ordering.");
}

await seed().catch(error => {
  // Do not print PostgreSQL details or passwords. API errors from TestApi are already sanitized.
  const safe = error instanceof Error && /^(?:Set |Fixture |TEST_INITIAL_STONE |Use three |Warehouse #1 |(?:GET|POST) \/)/.test(error.message);
  console.error(safe ? error.message : "Fixture setup failed. Check the isolated database and Service A readiness.");
  process.exitCode = 1;
});
