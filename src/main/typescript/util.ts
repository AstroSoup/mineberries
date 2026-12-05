import { setTimeout as sleep } from "node:timers/promises";

export class Refusal extends Error {
  constructor(readonly publicMessage: string, readonly retryable = false) {
    super(publicMessage);
  }
}

export class Cancelled extends Error {}
export class Disconnected extends Error {}
export class Busy extends Error {}

export function now(): string {
  return new Date().toISOString();
}

export function log(event: string, fields: Record<string, string | number | boolean | null> = {}): void {
  // Callers pass only controlled codes, task IDs, or explicitly safe fields, never Error objects or game chat.
  console.log(JSON.stringify({ time: now(), event, ...fields }));
}

export async function bounded<T>(promise: Promise<T>, ms: number, failure: () => Error): Promise<T> {
  let timer: NodeJS.Timeout | undefined;
  try {
    return await Promise.race([promise, new Promise<never>((_, reject) => {
      timer = setTimeout(() => reject(failure()), ms);
    })]);
  } finally {
    clearTimeout(timer);
  }
}

export async function pause(ms: number, signal?: AbortSignal): Promise<void> {
  if (signal?.aborted) return;
  await sleep(ms, undefined, { signal }).catch(error => {
    if (!signal?.aborted) throw error;
  });
}

export class Mutex {
  private end: Promise<void> = Promise.resolve();

  async run<T>(work: () => Promise<T>): Promise<T> {
    let release!: () => void;
    const previous = this.end;
    this.end = new Promise(resolve => { release = resolve; });
    await previous;
    try { return await work(); }
    finally { release(); }
  }
}
