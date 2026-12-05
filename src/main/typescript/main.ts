import { Banker } from "./banker.js";
import { Session } from "./bot.js";
import { Broker } from "./broker.js";
import { loadConfig, type Config } from "./config.js";
import { Courier } from "./courier.js";
import { Engine } from "./engine.js";
import { Fleet } from "./fleet.js";
import { startHealth } from "./health.js";
import { Catalog } from "./items.js";
import { Store } from "./store.js";
import { Supervisor, Warehouses } from "./supervisor.js";
import { log, Refusal } from "./util.js";
import { World } from "./world.js";

async function start(config: Config): Promise<void> {
  const stop = new AbortController();
  const ownerLost = () => {
    log("database_ownership_lost");
    process.exitCode = 1;
    stop.abort();
  };
  const store = new Store(config.database, config.storageKey, ownerLost);
  const stopRequest = () => { stop.abort(); };
  process.once("SIGINT", stopRequest);
  process.once("SIGTERM", stopRequest);
  try {
    await store.open();
    if (stop.signal.aborted) return;
    const bankSession = new Session(config.settings.server, config.banker, config.banker.registerOnFirstJoin);
    const supervisorSession = new Session(config.settings.server, config.supervisor, config.supervisor.registerOnFirstJoin);
    const catalog = new Catalog(config.settings.catalog);
    const sites = new Warehouses(config.settings.warehouses);
    const banker = new Banker(bankSession, store, config.settings.trustLivePaymentTimestamps);
    const supervisor = new Supervisor(new World(supervisorSession), sites, catalog);
    const fleet = new Fleet(config.settings, store, sites, config.keys);
    const courier = new Courier(config.settings, sites, catalog);
    const broker = new Broker(config.broker, store);
    const closeHealth = startHealth(config.health, store, broker, bankSession, supervisorSession);
    let shutdown: Promise<unknown> | undefined;
    const closeSessions = () => {
      shutdown ??= Promise.allSettled([bankSession.stop(), supervisorSession.stop(), fleet.stop()]);
    };
    stop.signal.addEventListener("abort", closeSessions, { once: true });
    bankSession.start();
    supervisorSession.start();
    log("service_b_started");
    try {
      await Promise.all([
        broker.run(stop.signal),
        new Engine(store, fleet, banker, supervisor, courier).run(stop.signal),
      ]);
    } finally {
      stop.abort();
      closeHealth();
      closeSessions();
      await shutdown;
    }
  } finally {
    await store.close();
    process.off("SIGINT", stopRequest);
    process.off("SIGTERM", stopRequest);
  }
}

let config: Config | undefined;
try { config = loadConfig(); }
catch (error) {
  log("service_b_configuration_invalid", { reason: error instanceof Error ? error.message : "Invalid configuration" });
  process.exitCode = 1;
}
if (config) {
  try { await start(config); }
  catch (error) {
    log("service_b_startup_failed", { reason: error instanceof Refusal ? error.publicMessage : "Could not start Service B" });
    process.exitCode = 1;
  }
}
