import { readFileSync } from "node:fs";
import { Ajv2020 } from "ajv/dist/2020.js";

export interface Point {
  world: string;
  x: number;
  y: number;
  z: number;
}

export interface ItemAmount {
  itemId: number | null;
  material: string;
  quantity: number;
}

export interface Transport {
  orderId: number;
  pickupContainer: Point;
  dropoffContainer: Point;
  allowFallback: boolean;
  delivery?: { items: ItemAmount[]; pickupAllocationId: string | null; dropoffAllocationId: string | null; purchaseAtPickup?: boolean };
}

export interface Credential {
  keyId: string;
  ciphertext: string;
}

export interface Payloads {
  "banker.send_verification_code": { nickname: string; code: string };
  "banker.collect_payment": { payerNickname: string; amount: number; timeoutSeconds: number };
  "banker.send_payment": { recipientNickname: string; amount: number };
  "supervisor.run_inventory": { warehouseId: number; expectedItems: ItemAmount[] };
  "supervisor.reserve_parcel_point": { warehouseId: number; minimumSlots: number; reusable?: true };
  "supervisor.release_parcel_point": { allocationId: string };
  "supervisor.load_courier_parcel": { warehouseId: number; parcelPoint: Point; items: ItemAmount[]; allocationId?: string };
  "supervisor.unload_courier_parcel": { warehouseId: number; parcelPoint: Point; allocationId?: string; declaredItems?: ItemAmount[] };
  "courier.transport_parcel": Transport;
  "courier.deliver_order": {
    orderId: number; pickupPoint: Point; pickupContainer: Point; dropoffPoint: Point; dropoffContainer: Point | null;
  };
  "courier.manage_registration": { nickname: string; action: "REGISTER" | "DRAIN"; credential: Credential | null };
  "courier.inspect_registry": Record<string, unknown>;
}

export type TaskType = keyof Payloads;
export function supportsVersion(task: Task): boolean {
  if (task.schemaVersion === 1) return true;
  return task.schemaVersion === 2 && (task.type === "courier.transport_parcel" ||
    task.type === "supervisor.reserve_parcel_point" || task.type === "supervisor.load_courier_parcel" ||
    task.type === "supervisor.unload_courier_parcel");
}
export type Task<K extends TaskType = TaskType> = {
  [T in K]: {
    messageId: string;
    kind: "task";
    type: T;
    schemaVersion: number;
    expiresAt?: string;
    payload: Payloads[T];
  };
}[K];
export type Cancel = { messageId: string; kind: "cancel"; schemaVersion: number };
export type EventType = "ACCEPTED" | "PROGRESS" | "COMPLETED" | "FAILED" | "CANCELED";
export interface TaskEvent {
  messageId: string;
  version: number;
  type: EventType;
  occurredAt: string;
  payload: object;
}

export type Disposition = "DELIVERED" | "EMPTY_PICKUP" | "NOT_PICKED_UP" | "RETURNED" | "LOST" | "UNRESOLVED";
export interface PickupProof {
  orderId: number;
  courierNickname: string;
  container: Point;
  items: ItemAmount[];
  observedAt: string;
}
export interface ParcelResult {
  orderId: number;
  courierNickname: string | null;
  disposition: Disposition;
  reason: "NONE" | "BLOCKED_DROPOFF" | "CANCELLATION";
  container: Point | null;
  usedFallback: boolean;
  pickedUpItems: ItemAmount[];
  locatedItems: ItemAmount[];
  pickup?: PickupProof;
  finishedAt: string;
}

export const results: Record<TaskType, string> = {
  "banker.send_verification_code": "verificationCodeDeliveryResult",
  "banker.collect_payment": "paymentCollectedResult",
  "banker.send_payment": "paymentSentResult",
  "supervisor.run_inventory": "inventoryReport",
  "supervisor.reserve_parcel_point": "parcelPointReserved",
  "supervisor.release_parcel_point": "parcelPointReleased",
  "supervisor.load_courier_parcel": "courierParcelLoadResult",
  "supervisor.unload_courier_parcel": "courierParcelUnloadResult",
  "courier.transport_parcel": "parcelTransportResult",
  "courier.deliver_order": "deliveryResult",
  "courier.manage_registration": "courierRegistrationResult",
  "courier.inspect_registry": "courierRegistryResult",
};

const schemas = new URL("../../../documentation/schemas/", import.meta.url);
const schemaId = "https://mineberries.example/schemas/";
const ajv = new Ajv2020({ strict: false, multipleOfPrecision: 8 });
for (const name of ["common", "payloads", "task", "cancel", "event"]) {
  ajv.addSchema(JSON.parse(readFileSync(new URL(`${name}.schema.json`, schemas), "utf8")));
}
const taskValidator = ajv.getSchema<Task>(`${schemaId}task.schema.json`)!;
const cancelValidator = ajv.getSchema<Cancel>(`${schemaId}cancel.schema.json`)!;
const eventValidator = ajv.getSchema<TaskEvent>(`${schemaId}event.schema.json`)!;
const resultValidators = new Map(Object.entries(results).map(([type, def]) => [
  type, ajv.compile({ $ref: `${schemaId}payloads.schema.json#/$defs/${def}` }),
]));

export function decodeMessage(body: Buffer): Task | Cancel | undefined {
  if (body.length > 256 * 1024) return;
  let value: unknown;
  try {
    value = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(body));
  } catch {
    return;
  }
  if (taskValidator(value) || cancelValidator(value)) {
    const message = value as Task | Cancel;
    if (message.kind === "cancel" && message.schemaVersion !== 1) return;
    return { ...message, messageId: message.messageId.toLowerCase() };
  }
}

export function verifyEvent(taskType: TaskType, event: TaskEvent): void {
  if (!eventValidator(event) || (event.type === "COMPLETED" && !resultValidators.get(taskType)!(event.payload))) {
    throw new Error("Service B produced an invalid contract event");
  }
}

export const nicknamePattern = /^[A-Za-z0-9_]{3,16}$/;
export const pointKey = (p: Point): string => `${p.world}|${p.x}|${p.y}|${p.z}`;
export const samePoint = (a: Point, b: Point): boolean => pointKey(a) === pointKey(b);
export const normalizedMaterial = (value: string): string => value.trim().toLowerCase().replace(/^minecraft:/, "");
