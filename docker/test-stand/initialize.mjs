import { generateKeyPairSync, randomBytes } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";

const setup = ".mineberries-test";
if (existsSync(".env.test") || existsSync(setup)) {
  throw new Error("A test setup already exists; keep its keys or move it aside before initializing a different stand");
}
const otp = randomBytes(32).toString("base64");
const storage = randomBytes(32).toString("base64");
const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048,
  privateKeyEncoding: { type: "pkcs8", format: "pem" },
  publicKeyEncoding: { type: "spki", format: "der" },
});
mkdirSync(setup, { mode: 0o700 });
writeFileSync(`${setup}/courier.pem`, privateKey, { mode: 0o600, flag: "wx" });
const tls = spawnSync("openssl", ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "365", "-subj", "/CN=localhost",
  "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1", "-keyout", `${setup}/localhost.key`, "-out", `${setup}/localhost.crt`]);
if (tls.status !== 0) throw new Error("OpenSSL could not generate the local HTTPS certificate");
const env = readFileSync(".env.test.example", "utf8")
  .replace(/^MINEBERRIES_AUTH_OTP_KEY=$/m, `MINEBERRIES_AUTH_OTP_KEY=${otp}`)
  .replace(/^MINEBERRIES_COURIER_CREDENTIAL_PUBLIC_KEY=$/m, `MINEBERRIES_COURIER_CREDENTIAL_PUBLIC_KEY=${publicKey.toString("base64")}`)
  .replace(/^BOT_STORAGE_KEY=$/m, `BOT_STORAGE_KEY=${storage}`);
writeFileSync(".env.test", env, { mode: 0o600, flag: "wx" });
console.log("Initialized .env.test and local HTTPS/key files. Fill in test-server account settings before starting B.");
