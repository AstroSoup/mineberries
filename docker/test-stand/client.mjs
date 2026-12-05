const SESSION = "__Host-mineberries_session";
const CSRF = "__Host-mineberries_csrf";

export class TestApi {
  #cookies = new Map();

  constructor(base) {
    this.base = new URL(base);
  }

  async request(path, { method = "GET", data, key, status } = {}) {
    if (!path.startsWith("/") || path.startsWith("//")) throw new Error("API path must stay on the test stand");
    if (method !== "GET" && !this.#cookies.has(CSRF)) await this.request("/auth/csrf");
    const headers = new Headers({ Accept: "application/json" });
    if (this.#cookies.size) headers.set("Cookie", [...this.#cookies].map(([k, v]) => `${k}=${v}`).join("; "));
    if (method !== "GET" && this.#cookies.has(CSRF)) headers.set("X-CSRF-Token", this.#cookies.get(CSRF));
    if (data !== undefined) headers.set("Content-Type", "application/json");
    if (key) headers.set("Idempotency-Key", key);
    const response = await fetch(new URL(path, this.base), { method, headers, redirect: "error",
      body: data === undefined ? undefined : JSON.stringify(data), signal: AbortSignal.timeout(15_000) });
    for (const cookie of response.headers.getSetCookie()) {
      const match = /^([^=;]+)=([^;]*)/.exec(cookie);
      if (!match || ![SESSION, CSRF].includes(match[1])) continue;
      if (match[2]) this.#cookies.set(match[1], match[2]); else this.#cookies.delete(match[1]);
    }
    const body = response.headers.get("content-type")?.includes("json") ? await response.json() : undefined;
    if (status === undefined ? !response.ok : response.status !== status) {
      const safeCode = typeof body?.code === "string" && /^[a-z_]+$/.test(body.code) ? ` (${body.code})` : "";
      throw new Error(`${method} ${path} returned ${response.status}${safeCode}`);
    }
    return body;
  }

  async login(nickname, password) {
    await this.request("/auth/csrf");
    const session = await this.request("/auth/session", { method: "POST", data: { nickname, password } });
    await this.request("/auth/csrf");
    return session;
  }
}

export function required(name) {
  const value = process.env[name];
  if (!value) throw new Error(`Set ${name} in the test stand environment`);
  return value;
}
