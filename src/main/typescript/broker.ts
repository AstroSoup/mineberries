import amqp, { type Channel, type ChannelModel, type ConfirmChannel } from "amqplib";
import type { Config } from "./config.js";
import type { Store } from "./store.js";
import { bounded, log, pause } from "./util.js";
import { decodeMessage, type TaskEvent } from "./wire.js";

type BrokerConfig = Config["broker"];

export async function declareTopology(channel: Channel, config: BrokerConfig): Promise<void> {
  for (const [source, exchange, dead] of [
    [config.tasks, config.tasksDlx, config.tasksDlq], [config.events, config.eventsDlx, config.eventsDlq],
  ] as const) {
    await channel.assertExchange(exchange, "direct", { durable: true });
    await channel.assertQueue(dead, { durable: true, arguments: { "x-queue-type": "classic" } });
    await channel.bindQueue(dead, exchange, dead);
    await channel.assertQueue(source, { durable: true, arguments: {
      "x-queue-type": "quorum", "x-dead-letter-exchange": exchange, "x-dead-letter-routing-key": dead,
      "x-delivery-limit": config.deliveryLimit,
    } });
  }
}

export function publishEvent(channel: ConfirmChannel, queue: string, event: TaskEvent): Promise<void> {
  const key = `${event.messageId}:${event.version}`;
  return bounded(new Promise<void>((resolve, reject) => {
    const cleanup = () => {
      channel.off("return", returned);
      channel.off("close", closed);
    };
    const closed = () => { cleanup(); reject(new Error("Publisher channel closed")); };
    const returned = (message: { properties: { correlationId?: string } }) => {
      if (message.properties.correlationId !== key) return;
      cleanup();
      reject(new Error("Event was unroutable"));
    };
    channel.on("return", returned);
    channel.once("close", closed);
    try {
      channel.sendToQueue(queue, Buffer.from(JSON.stringify(event)), {
        correlationId: key, messageId: event.messageId, mandatory: true, persistent: true,
        contentType: "application/json", type: event.type,
      }, error => {
        cleanup();
        if (error) reject(new Error("Broker did not confirm event")); else resolve();
      });
    } catch {
      cleanup();
      reject(new Error("Could not publish event"));
    }
  }), 5000, () => new Error("Event confirmation timed out"));
}

export class Broker {
  private connection: ChannelModel | undefined;
  private readonly deliveries = new Set<Promise<void>>();
  private online = false;

  constructor(private readonly config: BrokerConfig, private readonly store: Store) {}
  ready(): boolean { return this.online; }

  async run(signal: AbortSignal): Promise<void> {
    let retry = 500;
    while (!signal.aborted) {
      let online = true;
      const started = Date.now();
      const stop = () => { online = false; this.online = false; };
      try {
        const connection = await amqp.connect(this.config.connection, { timeout: 5000 });
        this.connection = connection;
        connection.on("error", stop);
        connection.on("close", stop);
        const consumer = await connection.createChannel();
        const publisher = await connection.createConfirmChannel();
        for (const channel of [consumer, publisher]) {
          channel.on("error", stop);
          channel.on("close", stop);
        }
        await declareTopology(consumer, this.config);
        await consumer.prefetch(16);
        await consumer.consume(this.config.tasks, message => {
          if (!message) { stop(); return; }
          const work = (async () => {
            const decoded = message.properties.contentType === "application/json" && decodeMessage(message.content);
            if (!decoded) { consumer.reject(message, false); return; }
            try {
              await this.store.ingest(decoded);
              consumer.ack(message);
            } catch {
              // Close the consumer with the message unacked. Do not burn through the
              // quorum delivery limit in a tight loop while PostgreSQL is unavailable.
              stop();
            }
          })().catch(stop);
          this.deliveries.add(work);
          void work.finally(() => this.deliveries.delete(work));
        });
        this.online = online;
        if (online) log("broker_connected");
        while (online && !signal.aborted) {
          const events = await this.store.unsent();
          for (const event of events) {
            if (!online || signal.aborted) break;
            await publishEvent(publisher, this.config.events, event);
            await this.store.sent(event);
          }
          if (!events.length) await pause(200, signal);
        }
      } catch {
        if (!signal.aborted) log("broker_retry");
      } finally {
        this.online = false;
        const connection = this.connection;
        this.connection = undefined;
        if (connection) await bounded(connection.close(), 2500, () => new Error("Broker close timed out")).catch(() => {});
        await Promise.allSettled([...this.deliveries]);
      }
      if (Date.now() - started > 60_000) retry = 500;
      await pause(retry / 2 + Math.random() * retry / 2, signal);
      retry = Math.min(retry * 2, 15_000);
    }
  }
}
