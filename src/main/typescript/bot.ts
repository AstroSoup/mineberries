import mineflayer, { type Bot } from "mineflayer";
import pathfinderPackage from "mineflayer-pathfinder";
import { authMeNotice, type AuthMeFailure } from "./authme.js";
import type { Account, Settings } from "./config.js";
import { bounded, Disconnected, log, pause } from "./util.js";

export interface Notice {
  text: string;
  position: string;
  sender: string | null | undefined;
  translate: string | undefined;
  at: number;
  connection: number;
}

type AuthCommand = "login" | "register";
type ReconnectReason = AuthMeFailure | "server_kick" | "client_error" | "spawn_not_observed" |
  "login_prompt_not_observed" | "server_dialog_only" | "login_confirmation_not_observed" |
  "registration_confirmation_not_observed" | "operator_account";
const slowReconnect = new Set<ReconnectReason>([
  "password_rejected", "registration_required", "registration_rejected", "manual_authentication_required", "login_rate_limited",
  "registration_confirmation_not_observed",
]);

export class Session {
  readonly nickname: string;
  private bot: Bot | undefined;
  private authenticated = false;
  private live = false;
  private operator = false;
  private worldName: string | undefined;
  private epoch = 0;
  private readonly stopSignal = new AbortController();
  private readonly notices = new Set<(notice: Notice) => void>();
  private readonly disconnects = new Set<() => void>();
  private readonly deaths = new Set<() => void>();
  private running: Promise<void> | undefined;

  constructor(private readonly server: Settings["server"], private readonly account: Account, private readonly register = true) {
    this.nickname = account.nickname;
  }

  start(): void {
    this.running ??= this.run().catch(() => log("game_session_stopped", { bot: this.nickname }));
  }

  async stop(): Promise<void> {
    this.stopSignal.abort();
    this.reset();
    await this.running;
  }

  reset(): void {
    const wasLive = this.live || this.authenticated;
    this.live = false;
    this.authenticated = false;
    if (wasLive) for (const fn of this.disconnects) fn();
    this.bot?.end("Session closed");
  }

  ready(): boolean {
    return !!this.bot && this.authenticated && this.live && !this.operator && this.bot.game.gameMode === "survival" &&
      this.bot.health > 0 && !!this.world() && !!this.bot.blockAt(this.bot.entity.position.floored(), false);
  }

  world(): string | undefined {
    if (!this.worldName) return;
    return Object.entries(this.server.worlds).find(([, protocolName]) => protocolName === this.worldName)?.[0];
  }

  player(): Bot {
    if (!this.ready() || !this.bot) throw new Disconnected();
    return this.bot;
  }

  get connection(): number { return this.epoch; }

  onNotice(fn: (message: Notice) => void): () => void {
    this.notices.add(fn);
    return () => { this.notices.delete(fn); };
  }

  onGap(fn: () => void): () => void {
    this.disconnects.add(fn);
    return () => { this.disconnects.delete(fn); };
  }

  onDeath(fn: () => void): () => void {
    this.deaths.add(fn);
    return () => { this.deaths.delete(fn); };
  }

  private async run(): Promise<void> {
    const signal = this.stopSignal.signal;
    let backoff = 1000;
    while (!signal.aborted) {
      const started = Date.now();
      let reason: ReconnectReason | undefined;
      try { reason = await this.connect(); }
      catch {
        // A connection attempt can include sensitive commands in an upstream error; never print it.
        log("game_connection_failed", { bot: this.nickname, reason: "client_start_failed" });
        this.reset();
      }
      // A policy-rejected registration password won't change until the account is reconfigured.
      if (reason === "registration_password_contains_nickname" || reason === "registration_password_policy") return;
      if (Date.now() - started > 60_000) backoff = 1000;
      const retryDelay = reason && slowReconnect.has(reason) ? 60_000 : backoff / 2 + Math.random() * backoff / 2;
      await pause(retryDelay, signal);
      backoff = Math.min(backoff * 2, 30_000);
    }
  }

  private async connect(): Promise<ReconnectReason | undefined> {
    this.epoch++;
    this.live = false;
    this.authenticated = false;
    this.worldName = undefined;
    this.operator = false;
    const bot = mineflayer.createBot({
      host: this.server.host, port: this.server.port, version: "1.21.11", username: this.nickname,
      auth: "offline", viewDistance: "short", hideErrors: true, logErrors: false, defaultChatPatterns: false,
    });
    this.bot = bot;
    const ended = Promise.withResolvers<void>();
    const commands = new Set<AuthCommand>();
    let prompt: AuthCommand | undefined;
    let reason: ReconnectReason | undefined;
    let authTimer: NodeJS.Timeout | undefined;
    let reachedSpawn = false;
    let confirmed = false;
    let sawDialog = false;

    const close = (why: ReconnectReason) => {
      if (reason || this.bot !== bot) return;
      reason = why;
      this.reset();
    };
    const deadline = setTimeout(() => {
      if (!this.live) close("spawn_not_observed");
      else if (!confirmed) {
        if (commands.has("login")) close("login_confirmation_not_observed");
        else if (commands.has("register")) close("registration_confirmation_not_observed");
        else close(sawDialog ? "server_dialog_only" : "login_prompt_not_observed");
      }
    }, 25_000);
    const answer = () => {
      if (authTimer || reason || !prompt || commands.has(prompt) || !this.live || confirmed) return;
      authTimer = setTimeout(() => {
        authTimer = undefined;
        if (!prompt || commands.has(prompt) || !this.live || this.bot !== bot || confirmed || reason) return;
        const password = this.account.password;
        commands.add(prompt);
        try { bot.chat(prompt === "login" ? `/login ${password}` : `/register ${password} ${password}`); }
        catch { close("client_error"); }
      }, 850);
    };
    const authenticated = () => {
      if (this.operator || confirmed || reason) return;
      this.authenticated = confirmed = true;
      if (reachedSpawn) clearTimeout(deadline);
      log("game_authenticated", { bot: this.nickname });
    };
    const world = (packet: { worldState?: { name?: string } }) => { this.worldName = packet.worldState?.name; };
    bot._client.on("login", world);
    bot._client.on("respawn", world);
    bot._client.on("show_dialog", () => { if (!confirmed) sawDialog = true; });
    bot._client.on("entity_status", (packet: { entityId: number; entityStatus: number }) => {
      if (packet.entityId === bot.entity?.id && packet.entityStatus >= 24 && packet.entityStatus <= 28) {
        this.operator = packet.entityStatus > 24;
        if (this.operator) {
          log("game_operator_account_refused", { bot: this.nickname });
          close("operator_account");
        }
      }
    });
    bot.on("spawn", () => {
      if (reason || this.stopSignal.signal.aborted) return;
      const physics = bot.physics as (Bot["physics"] & { playerHalfWidth?: number }) | undefined;
      if (bot.version === "1.21.11" && physics?.playerHalfWidth === 0.3) {
        // Match vanilla's float player width; the double default clips into a step on the server (mineflayer#3911).
        physics.playerHalfWidth = Math.fround(0.6) / 2;
      }
      reachedSpawn = this.live = true;
      if (confirmed) clearTimeout(deadline);
      answer();
    });
    bot.on("respawn", () => { this.live = false; });
    bot.on("death", () => {
      this.live = false;
      for (const fn of this.deaths) fn();
      for (const fn of this.disconnects) fn();
    });
    bot.on("message", (component, position, sender?: string | null) => {
      const text = component.toString().trim();
      if (reason || this.stopSignal.signal.aborted) return;
      if (!confirmed && position === "system" && sender == null) {
        const auth = authMeNotice(text);
        switch (auth) {
          case "register_prompt":
            if (!this.register) close("registration_required");
            else if (!prompt) { prompt = "register"; answer(); }
            break;
          case "login_prompt":
            prompt = "login";
            answer();
            break;
          case "registered":
            // AuthMe can require a separate login after registering. Registration itself is not authentication.
            if (commands.has("register")) { prompt = "login"; answer(); }
            break;
          case "login_confirmed":
            if (commands.size) authenticated();
            break;
          case "already_logged_in":
            if (commands.has("login")) authenticated();
            break;
          case "session_restored":
            authenticated();
            break;
          case "registration_password_contains_nickname":
          case "registration_password_policy":
            if (commands.has("register")) close(auth);
            break;
          case "password_rejected":
          case "registration_required":
          case "registration_rejected":
          case "manual_authentication_required":
          case "command_too_early":
          case "login_rate_limited":
            close(auth);
            break;
          default: break;
        }
        return;
      }
      if (!this.ready()) return;
      const notice: Notice = { text, position, sender, translate: component.translate, at: Date.now(), connection: this.epoch };
      for (const fn of this.notices) fn(notice);
    });
    bot.on("kicked", () => { reason ??= "server_kick"; });
    bot.on("error", () => close("client_error"));
    bot.once("end", () => {
      this.live = false;
      this.authenticated = false;
      this.bot = undefined;
      for (const fn of this.disconnects) fn();
      if (!this.stopSignal.signal.aborted) {
        log(confirmed ? "game_disconnected" : "game_authentication_blocked", {
          bot: this.nickname, reason: reason ?? "connection_ended", spawned: reachedSpawn,
          command: commands.has("login") ? "login" : commands.has("register") ? "register" : null,
        });
      }
      ended.resolve();
    });

    try {
      // Stop may arrive during a stalled TCP connect. In all cases the old client is ended before rejoining.
      await ended.promise;
      return reason;
    } finally {
      clearTimeout(deadline);
      clearTimeout(authTimer);
    }
  }

  async ticks(bot: Bot, count: number): Promise<void> {
    await bounded(bot.waitForTicks(count), 2500, () => new Disconnected());
    if (this.player() !== bot) throw new Disconnected();
  }
}

export function pathfinder(bot: Bot): Bot["pathfinder"] {
  if (!(bot as { pathfinder?: Bot["pathfinder"] }).pathfinder) {
    bot.loadPlugin(pathfinderPackage.pathfinder);
    const moves = new pathfinderPackage.Movements(bot);
    moves.canDig = false;
    moves.canOpenDoors = false;
    moves.allow1by1towers = false;
    moves.scafoldingBlocks = [];
    moves.allowParkour = false;
    moves.allowSprinting = false;
    moves.maxDropDown = 1;
    moves.infiniteLiquidDropdownDistance = false;
    bot.pathfinder.setMovements(moves);
  }
  return bot.pathfinder;
}
