// BugOS Device Protocol and shared vocabulary.
// The reference host speaks this as JSON; the wire encoding (Protobuf is proposed) is a transport detail.

export const PROTOCOL_VERSION = "1.0";
export const SDK_VERSION = "0.1.0";

export const ERROR_CODES = [
  "PERMISSION_DENIED",
  "DEVICE_DISCONNECTED",
  "CAPABILITY_UNAVAILABLE",
  "MODEL_NOT_INSTALLED",
  "RESOURCE_LIMIT",
  "INFERENCE_FAILED",
  "TIMEOUT",
  "OFFLINE_REQUIRED",
  "CANCELLED",
  "INVALID_REQUEST",
  "INVALID_PACKAGE",
] as const;
export type ErrorCode = (typeof ERROR_CODES)[number];

export class BugOSError extends Error {
  code: ErrorCode;
  constructor(code: ErrorCode, message?: string) {
    super(message ?? code);
    this.name = "BugOSError";
    this.code = code;
  }
}

export const PERMISSIONS = [
  "camera.capture",
  "microphone.record",
  "ai.text",
  "ai.vision",
  "ai.speech",
  "ai.embed",
  "audio.speak",
  "storage.private",
  "notifications",
  "haptics",
  "network",
] as const;
export type Permission = (typeof PERMISSIONS)[number];

export const EVENTS = [
  "device.connected",
  "device.disconnected",
  "device.battery.low",
  "button.pressed",
  "motion.detected",
  "ui.action",
  "settings.changed",
  "permission.revoked",
] as const;
export type EventName = (typeof EVENTS)[number];

/** Events that are routed only to the active (foreground) app. */
export const INPUT_EVENTS: readonly string[] = ["button.pressed", "ui.action"];

export const AI_CAPABILITIES = [
  "text.chat",
  "text.translate",
  "text.embed",
  "vision.analyze",
  "vision.ocr",
  "speech.transcribe",
] as const;
export type AICapability = (typeof AI_CAPABILITIES)[number];

export type DeviceType = "wearable" | "phone" | "glasses" | "robot" | "sensor" | "custom";

export interface Capability {
  available: boolean;
  [feature: string]: boolean;
}
/** Devices advertise what they can do, not what they are. */
export type Capabilities = Record<string, Capability>;

export interface DeviceInfo {
  deviceId: string;
  deviceType: DeviceType;
  name: string;
  model: string;
  firmwareVersion: string;
  protocolVersion: string;
  capabilities: Capabilities;
  battery: { level: number; charging: boolean };
}

/** `"camera.capture"` → camera is available and supports capture. `"speaker"` → speaker is available. */
export function hasCapability(caps: Capabilities, capability: string): boolean {
  const [group, feature] = capability.split(".");
  const c = caps[group];
  if (!c || !c.available) return false;
  return feature ? c[feature] === true : true;
}

export const ACTIONS = [
  "device.info",
  "device.sleep",
  "battery.get",
  "camera.capture",
  "microphone.record",
  "audio.play",
  "haptic.trigger",
  "led.set",
] as const;

export interface Command {
  protocolVersion: string;
  requestId: string;
  deviceId: string;
  type: "command";
  action: string;
  payload: Record<string, unknown>;
}
export interface Response {
  protocolVersion: string;
  requestId: string;
  deviceId: string;
  type: "response";
  ok: boolean;
  payload?: Record<string, unknown>;
  error?: { code: ErrorCode; message: string };
  timestamp: number;
}
export interface DeviceEvent {
  protocolVersion: string;
  deviceId: string;
  type: "event";
  event: string;
  payload: Record<string, unknown>;
  timestamp: number;
}
export type Message = Command | Response | DeviceEvent;

export function validateMessage(m: unknown): Message {
  const bad = (why: string) => new BugOSError("INVALID_REQUEST", `Invalid protocol message: ${why}`);
  if (typeof m !== "object" || m === null) throw bad("not an object");
  const o = m as Record<string, unknown>;
  if (typeof o.protocolVersion !== "string") throw bad("missing protocolVersion");
  if (o.protocolVersion.split(".")[0] !== PROTOCOL_VERSION.split(".")[0]) throw bad(`unsupported protocol ${o.protocolVersion}`);
  if (typeof o.deviceId !== "string" || !o.deviceId) throw bad("missing deviceId");
  if (o.type === "command") {
    if (typeof o.requestId !== "string" || typeof o.action !== "string") throw bad("command needs requestId and action");
    if (typeof o.payload !== "object" || o.payload === null) throw bad("command needs payload");
  } else if (o.type === "response") {
    if (typeof o.requestId !== "string" || typeof o.ok !== "boolean") throw bad("response needs requestId and ok");
  } else if (o.type === "event") {
    if (typeof o.event !== "string") throw bad("event needs a name");
  } else throw bad("unknown type");
  return o as unknown as Message;
}

/** A bidirectional link to one device: BLE, Wi-Fi, in-process, anything. */
export interface Transport {
  send(msg: Message): void;
  onMessage(fn: (msg: Message) => void): void;
  onClose(fn: () => void): void;
  close(): void;
}

/** Two connected in-process transports. Messages are JSON round-tripped, as they would be on a wire. */
export function createLoopback(): [Transport, Transport] {
  let open = true;
  const make = () => ({ msg: [] as ((m: Message) => void)[], close: [] as (() => void)[] });
  const a = make();
  const b = make();
  const end = (self: ReturnType<typeof make>, peer: ReturnType<typeof make>): Transport => ({
    send(msg) {
      if (!open) return;
      const wire = JSON.stringify(msg);
      queueMicrotask(() => {
        if (open) for (const fn of peer.msg) fn(JSON.parse(wire));
      });
    },
    onMessage: (fn) => void self.msg.push(fn),
    onClose: (fn) => void self.close.push(fn),
    close() {
      if (!open) return;
      open = false;
      for (const fn of [...a.close, ...b.close]) fn();
    },
  });
  return [end(a, b), end(b, a)];
}

export interface AppManifest {
  id: string;
  name: string;
  description: string;
  version: string;
  sdkVersion: string;
  entry: string;
  author: string;
  permissions: Permission[];
  events: EventName[];
  /** `optionalAi` lists capabilities the app can use but works without; setup offers them as optional. */
  requirements: { capabilities: string[]; ai: AICapability[]; optionalAi?: AICapability[] };
  resources: { memoryMB: number; backgroundExecution: boolean; networkAccess: boolean };
  /** Home-screen icon, drawn by BugOS from a fixed set of symbols. */
  icon?: { symbol: IconSymbol; color: string };
  /** Shown on the first screens of the app's setup, before permissions and models. */
  setup?: { highlights: { title: string; text: string }[] };
  /** The app's own settings. BugOS renders them, stores them and tells the app when they change. */
  settings?: Setting[];
}

export const ICON_SYMBOLS = ["eye", "translate", "leaf", "mic", "chat", "camera", "book", "spark", "bug"] as const;
export type IconSymbol = (typeof ICON_SYMBOLS)[number];

interface SettingBase {
  key: string;
  label: string;
  description?: string;
}
export type Setting =
  | (SettingBase & { type: "toggle"; default: boolean })
  | (SettingBase & { type: "choice"; default: string; options: { value: string; label: string }[] })
  | (SettingBase & { type: "text"; default: string; placeholder?: string });

/** Returns the reason a value is not valid for a setting, or null. */
export function settingProblem(setting: Setting, value: unknown): string | null {
  if (setting.type === "toggle") return typeof value === "boolean" ? null : "must be true or false";
  if (setting.type === "choice") return setting.options.some((o) => o.value === value) ? null : "is not one of the options";
  return typeof value === "string" && value.length <= 500 ? null : "must be text of at most 500 characters";
}

// ---------------------------------------------------------------------------------------------
// App screens. An app describes its screen as a list of blocks; BugOS draws them natively, so
// every app looks at home on the device and no app code runs in the UI.

export type Block =
  /** Live viewfinder of the camera the app would capture from. */
  | { type: "camera" }
  /** The action button. Tap, double-tap and hold arrive as `button.pressed`. */
  | { type: "trigger"; label?: string; hints?: string[] }
  | { type: "text"; text: string; style?: "title" | "body" | "caption" | "result" }
  | { type: "status"; text: string; busy?: boolean }
  /** A captured image, by handle. */
  | { type: "image"; image: { kind: "image"; id: string } }
  | { type: "list"; items: { title: string; subtitle?: string }[] }
  /** Buttons. A tap arrives as `ui.action` with `actionId`. */
  | { type: "actions"; items: { id: string; label: string; style?: "primary" | "secondary" }[] }
  /** Pick one. A change arrives as `ui.action` with `actionId` = `id` and `value`. */
  | { type: "choice"; id: string; label?: string; value: string; options: { value: string; label: string }[] };

export interface Screen {
  title?: string;
  blocks: Block[];
}

export const SCREEN_LIMITS = { blocks: 30, text: 4000, items: 50, label: 80 };

/** Returns the reason a screen is not valid, or null. Hosts call this on every `ui.render`. */
export function screenProblem(screen: unknown): string | null {
  const s = screen as Screen;
  const str = (v: unknown, max: number) => typeof v === "string" && v.length > 0 && v.length <= max;
  const opt = (v: unknown, max: number) => v === undefined || str(v, max);
  if (typeof s !== "object" || s === null || !Array.isArray(s.blocks)) return "a screen needs a list of blocks";
  if (!opt(s.title, SCREEN_LIMITS.label)) return "title is too long";
  if (s.blocks.length > SCREEN_LIMITS.blocks) return `a screen can have at most ${SCREEN_LIMITS.blocks} blocks`;
  for (const b of s.blocks as any[]) {
    if (typeof b !== "object" || b === null) return "a block must be an object";
    switch (b.type) {
      case "camera":
        break;
      case "trigger":
        if (!opt(b.label, SCREEN_LIMITS.label)) return "trigger label is too long";
        if (b.hints !== undefined && (!Array.isArray(b.hints) || b.hints.length > 3 || b.hints.some((h: unknown) => !str(h, 40)))) return "trigger hints must be up to three short strings";
        break;
      case "text":
        if (!str(b.text, SCREEN_LIMITS.text)) return "text block needs text";
        if (b.style !== undefined && !["title", "body", "caption", "result"].includes(b.style)) return `unknown text style "${b.style}"`;
        break;
      case "status":
        if (!str(b.text, 200)) return "status block needs text";
        break;
      case "image":
        if (typeof b.image !== "object" || b.image === null || typeof b.image.id !== "string") return "image block needs an image handle";
        break;
      case "list":
        if (!Array.isArray(b.items) || b.items.length > SCREEN_LIMITS.items) return "list has too many items";
        if (b.items.some((i: any) => typeof i !== "object" || i === null || !str(i.title, 500) || !opt(i.subtitle, 500))) return "list items need a title";
        break;
      case "actions":
        if (!Array.isArray(b.items) || b.items.length === 0 || b.items.length > 6) return "actions need one to six buttons";
        if (b.items.some((i: any) => typeof i !== "object" || i === null || !str(i.id, 40) || !str(i.label, 40))) return "each action needs an id and a label";
        break;
      case "choice":
        if (!str(b.id, 40) || !opt(b.label, SCREEN_LIMITS.label)) return "choice needs an id";
        if (!Array.isArray(b.options) || b.options.length < 2 || b.options.length > 12) return "choice needs two to twelve options";
        if (b.options.some((o: any) => typeof o !== "object" || o === null || !str(o.value, 40) || !str(o.label, 40))) return "each option needs a value and a label";
        if (!b.options.some((o: any) => o.value === b.value)) return "choice value must be one of its options";
        break;
      default:
        return `unknown block type "${b.type}"`;
    }
  }
  return null;
}

/** True if the screen has controls that report back through `ui.action`. */
export function screenIsInteractive(screen: Screen): boolean {
  return screen.blocks.some((b) => b.type === "actions" || b.type === "choice");
}

