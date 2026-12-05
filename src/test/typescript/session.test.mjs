import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { test } from "node:test";
import minecraftData from "minecraft-data";
import mineflayer from "mineflayer";
import blockFactory from "prismarine-block";
import physicsEngine from "prismarine-physics";
import { Vec3 } from "vec3";
import { Session } from "../../../build/libs/dist/bot.js";
import { loadConfig } from "../../../build/libs/dist/config.js";

const password = "test-only-password";
const registerPrompt = "Please, register to the server with the command: /register <password> <ConfirmPassword>";
const loginPrompt = "Please, login with the command: /login <password>";

function fixture(t, register) {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const bot = new EventEmitter();
  const commands = [], logs = [];
  bot._client = new EventEmitter();
  bot.entity = { id: 20, position: { floored: () => ({ x: 0, y: 64, z: 0 }) } };
  bot.game = { gameMode: "survival" };
  bot.health = 20;
  bot.blockAt = () => ({ name: "air" });
  bot.chat = command => commands.push(command);
  bot.end = () => bot.emit("end");
  const createBot = t.mock.method(mineflayer, "createBot", () => bot);
  t.mock.method(console, "log", encoded => logs.push(JSON.parse(encoded)));

  const session = new Session({ host: "localhost", port: 25565, worlds: { overworld: "minecraft:overworld" } },
    { nickname: "TestCourier", password }, register);
  t.after(() => session.stop());
  session.start();
  const spawn = () => {
    bot._client.emit("login", { worldState: { name: "minecraft:overworld" } });
    bot.emit("spawn");
  };
  const notice = (text, position = "system", sender = null) => bot.emit("message", { toString: () => text }, position, sender);
  return { bot, session, spawn, notice, commands, logs, createBot };
}

test("a role with registration disabled reports the actual AuthMe requirement without submitting a password", t => {
  const f = fixture(t, false);
  f.spawn();
  f.notice(registerPrompt);
  assert.equal(f.session.ready(), false);
  assert.deepEqual(f.commands, []);
  assert.equal(f.logs.at(-1).event, "game_authentication_blocked");
  assert.equal(f.logs.at(-1).reason, "registration_required");
  assert.equal(f.logs.at(-1).command, null);
});

test("a bot registers by default and waits for confirmed login, not just registration success", t => {
  const f = fixture(t);
  f.notice(registerPrompt, "chat", "some-player");
  f.spawn();
  t.mock.timers.tick(850);
  assert.deepEqual(f.commands, []);

  f.notice(registerPrompt);
  f.notice(registerPrompt);
  t.mock.timers.tick(850);
  assert.deepEqual(f.commands, [`/register ${password} ${password}`]);
  assert.equal(f.session.ready(), false);
  f.notice("Successfully registered!");
  assert.equal(f.session.ready(), false);
  f.notice(loginPrompt);
  t.mock.timers.tick(850);
  assert.deepEqual(f.commands, [`/register ${password} ${password}`, `/login ${password}`]);
  f.notice("You're already logged in!");
  assert.equal(f.session.ready(), true);
  assert.equal(f.logs.at(-1).event, "game_authenticated");
  assert.equal(JSON.stringify(f.logs).includes(password), false);
});

test("AuthMe rejecting a nickname in the registration password stops the session without retrying it", async t => {
  const f = fixture(t);
  f.spawn();
  f.notice(registerPrompt);
  t.mock.timers.tick(850);
  f.notice("§cYou can't use your name as password, please choose another one...");
  assert.equal(f.logs.at(-1).reason, "registration_password_contains_nickname");
  assert.equal(f.logs.at(-1).command, "register");
  assert.equal(f.session.ready(), false);
  await Promise.resolve();
  await Promise.resolve();
  t.mock.timers.tick(90_000);
  assert.equal(f.createBot.mock.callCount(), 1);
  assert.equal(f.commands.length, 1);
  assert.equal(JSON.stringify(f.logs).includes(password), false);
});

test("unconfirmed registration is reported separately from unconfirmed login", t => {
  const f = fixture(t);
  f.spawn();
  f.notice(registerPrompt);
  t.mock.timers.tick(850);
  t.mock.timers.tick(25_000);
  assert.equal(f.logs.at(-1).reason, "registration_confirmation_not_observed");
  assert.equal(f.session.ready(), false);
});

test("an enrolled account submits login once and never repeats a rejected password on the same connection", t => {
  const f = fixture(t);
  f.notice(loginPrompt);
  f.spawn();
  t.mock.timers.tick(850);
  f.notice(loginPrompt);
  t.mock.timers.tick(850);
  assert.deepEqual(f.commands, [`/login ${password}`]);
  f.notice("Wrong password!");
  assert.equal(f.session.ready(), false);
  assert.equal(f.logs.at(-1).reason, "password_rejected");
  assert.equal(f.logs.at(-1).command, "login");
  assert.equal(JSON.stringify(f.logs).includes(password), false);
});

test("spawn alone and unsolicited login success do not establish access", t => {
  const f = fixture(t);
  f.spawn();
  f.notice("Successful login!");
  f.notice("Logged-in due to Session Reconnection.", "chat", "some-player");
  t.mock.timers.tick(25_000);
  assert.equal(f.session.ready(), false);
  assert.deepEqual(f.commands, []);
  assert.equal(f.logs.at(-1).reason, "login_prompt_not_observed");
});

test("an exact server-side AuthMe session restoration does not send credentials again", t => {
  const f = fixture(t);
  f.spawn();
  f.notice("Logged-in due to Session Reconnection.");
  assert.equal(f.session.ready(), true);
  assert.deepEqual(f.commands, []);
});

test("a server-observed operator account is refused without sending any credentials", t => {
  const f = fixture(t);
  f.spawn();
  f.bot._client.emit("entity_status", { entityId: f.bot.entity.id, entityStatus: 28 });
  f.notice(registerPrompt);
  t.mock.timers.tick(850);
  assert.equal(f.session.ready(), false);
  assert.deepEqual(f.commands, []);
  assert.equal(f.logs.at(-1).reason, "operator_account");
});

test("a Paper 1.21.11 session approaches a one-block step without overlapping it and can jump onto it", t => {
  const f = fixture(t);
  const version = "1.21.11", registry = minecraftData(version), Block = blockFactory(version);
  const world = { getBlock(pos) {
    const solid = pos.y < 64 || (pos.y === 64 && pos.x >= 1);
    const block = Block.fromStateId(registry.blocksByName[solid ? "stone" : "air"].defaultState, 0);
    block.position = pos.clone();
    return block;
  } };
  const physics = physicsEngine.Physics(registry, world);
  const walkToStep = () => {
    const player = { version, entity: { position: new Vec3(0.5, 64, 0.5), velocity: new Vec3(0, 0, 0),
      onGround: true, yaw: -Math.PI / 2, pitch: 0, effects: {}, attributes: {} },
    inventory: { slots: [] }, jumpTicks: 0, jumpQueued: false, fireworkRocketDuration: 0 };
    const state = new physicsEngine.PlayerState(player, {
      forward: true, back: false, left: false, right: false, jump: false, sprint: false, sneak: false,
    });
    for (let i = 0; i < 20; i++) physics.simulatePlayer(state, world);
    return state;
  };

  const vanillaHalfWidth = Math.fround(0.6) / 2;
  physics.playerHalfWidth = 0.3; // Unpatched simulation stops too far into the server's collision box.
  assert.ok(walkToStep().pos.x + vanillaHalfWidth > 1);
  f.bot.version = version;
  f.bot.physics = physics;
  f.spawn();
  const state = walkToStep();
  assert.ok(state.onGround && state.isCollidedHorizontally);
  assert.equal(state.pos.x + vanillaHalfWidth, 1);
  state.control.jump = true;
  for (let i = 0; i < 18 && !(state.onGround && state.pos.y === 65); i++) physics.simulatePlayer(state, world);
  assert.ok(state.onGround && state.pos.y === 65 && state.pos.x > 1);
});

test("the collision compatibility fix preserves other versions and nondefault dimensions", t => {
  const f = fixture(t);
  f.bot.version = "1.21.8";
  f.bot.physics = { playerHalfWidth: 0.3 };
  f.spawn();
  assert.equal(f.bot.physics.playerHalfWidth, 0.3);
  f.bot.version = "1.21.11";
  f.bot.physics.playerHalfWidth = 0.31;
  f.spawn();
  assert.equal(f.bot.physics.playerHalfWidth, 0.31);
});

test("banker and supervisor registration default to enabled and honor an explicit role opt-out", () => {
  const original = process.env;
  try {
    process.env = {
      BOT_CONFIG_FILE: "config/service-b.example.json",
      BOT_BANKER_PASSWORD: password, BOT_SUPERVISOR_PASSWORD: password,
      BOT_STORAGE_KEY: Buffer.alloc(32).toString("base64"),
      BOT_DB_NAME: "test_db", BOT_DB_USER: "test_db_user", BOT_DB_PASSWORD: password,
      BOT_RABBITMQ_USERNAME: "test_rabbit_user", BOT_RABBITMQ_PASSWORD: password, BOT_RABBITMQ_VHOST: "test_vhost",
    };
    const defaults = loadConfig();
    assert.equal(defaults.banker.registerOnFirstJoin, true);
    assert.equal(defaults.supervisor.registerOnFirstJoin, true);
    process.env.BOT_BANKER_AUTHME_REGISTER = "false";
    const override = loadConfig();
    assert.equal(override.banker.registerOnFirstJoin, false);
    assert.equal(override.supervisor.registerOnFirstJoin, true);
  } finally {
    process.env = original;
  }
});
