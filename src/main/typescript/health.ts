import { createServer } from "node:http";
import type { Broker } from "./broker.js";
import type { Session } from "./bot.js";
import type { Config } from "./config.js";
import type { Store } from "./store.js";
import { log } from "./util.js";

/** Local operational readiness. Never exposes accounts, connection strings or game data. */
export function startHealth(config: Config["health"], store: Store, broker: Broker, banker: Session, supervisor: Session) {
  const server = createServer((request, response) => {
    if (request.method !== "GET" || request.url !== "/health") {
      response.writeHead(404).end();
      return;
    }
    void (async () => {
      const queue = await store.health().catch(() => null);
      const status = { database: queue !== null, broker: broker.ready(), banker: banker.ready(), supervisor: supervisor.ready() };
      const up = Object.values(status).every(Boolean);
      response.writeHead(up ? 200 : 503, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      response.end(JSON.stringify({ status: up ? "UP" : "DOWN", ...status, queue }));
    })().catch(() => response.destroy());
  });
  server.on("error", () => log("health_listener_unavailable"));
  server.listen(config.port, config.host);
  return () => { server.close(); server.closeAllConnections(); };
}
