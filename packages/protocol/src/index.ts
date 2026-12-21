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
  | { type: "text"; text: string; style?: "title" | "body" | "caption" | "result" | "hero" }
  | { type: "status"; text: string; busy?: boolean }
  /** A captured image, by handle. */
  | { type: "image"; image: { kind: "image"; id: string } }
  /**
   * Rows. A row with an `id` can be tapped (`ui.action` with that id); `trailing` is a short note at its
   * end; `remove` puts a small delete control on it, which sends `ui.action` with that id instead.
   */
  | { type: "list"; items: { title: string; subtitle?: string; id?: string; trailing?: string; remove?: string }[] }
  /** Buttons. A tap arrives as `ui.action` with `actionId`. */
  | { type: "actions"; items: { id: string; label: string; style?: "primary" | "secondary" }[] }
  /** Pick one. A change arrives as `ui.action` with `actionId` = `id` and `value`. */
  | { type: "choice"; id: string; label?: string; value: string; options: { value: string; label: string }[] }
  /**
   * A conversation. The screen stays scrolled to the newest message. An assistant's text is drawn as
   * Markdown (headings, lists, bold, code). `sources` are pages it used, which the user can open;
   * `actions` are small buttons under it; `pending` shows it as still being written.
   */
  | { type: "messages"; items: ChatMessage[] }
  /** A box to type in, kept at the bottom of the screen. Sending arrives as `ui.action` with `actionId` = `id` and the text as `value`. */
  /**
   * With `attach`, the user can add photos and text files to what they send; they arrive as
   * `attachments` on the same `ui.action`, and the text may then be empty.
   */
  | { type: "input"; id: string; placeholder?: string; label?: string; busy?: boolean; attach?: boolean };

/** Something the user attached in an input. An image is a handle, as from the camera; a file is its text. */
export type Attachment =
  | { kind: "image"; name: string; image: { kind: "image"; id: string; mime: string; size: number; deviceId: string } }
  | { kind: "file"; name: string; mime: string; text: string; truncated: boolean };

export const ATTACH_LIMITS = { count: 4, bytes: 8_000_000, text: 20_000 };

export interface ChatMessage {
  role: "user" | "assistant";
  text: string;
  note?: string;
  sources?: { title: string; url: string }[];
  actions?: { id: string; label: string }[];
  pending?: boolean;
  /** The text is an answer still being written: drawn as the answer so far. */
  streaming?: boolean;
  /** What the user attached to this message. An `image` handle is drawn as a thumbnail for as long as the app keeps showing it. */
  attachments?: { name: string; image?: { kind: "image"; id: string } }[];
}

export const TOOLBAR_ICONS = ["plus", "list", "edit", "trash", "search", "spark"] as const;

export interface Screen {
  title?: string;
  /** Up to three buttons in the screen's header. A tap arrives as `ui.action` with the button's id. */
  toolbar?: { id: string; icon: (typeof TOOLBAR_ICONS)[number]; label: string }[];
  /** When set, going back sends `ui.action` with this id instead of leaving the app: for an app's own inner screens. */
  back?: string;
  blocks: Block[];
}

export const SCREEN_LIMITS = { blocks: 30, text: 8000, items: 50, label: 80, input: 4000 };

/** Returns the reason a screen is not valid, or null. Hosts call this on every `ui.render`. */
export function screenProblem(screen: unknown): string | null {
  const s = screen as Screen;
  const str = (v: unknown, max: number) => typeof v === "string" && v.length > 0 && v.length <= max;
  const opt = (v: unknown, max: number) => v === undefined || str(v, max);
  if (typeof s !== "object" || s === null || !Array.isArray(s.blocks)) return "a screen needs a list of blocks";
  if (!opt(s.title, SCREEN_LIMITS.label)) return "title is too long";
  if (!opt(s.back, 40)) return "back must be an action id";
  if (s.toolbar !== undefined) {
    if (!Array.isArray(s.toolbar) || s.toolbar.length > 3) return "a toolbar has up to three buttons";
    if (s.toolbar.some((t: any) => typeof t !== "object" || t === null || !str(t.id, 40) || !str(t.label, 40) || !TOOLBAR_ICONS.includes(t.icon))) return "each toolbar button needs an id, a label and a known icon";
  }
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
        if (b.style !== undefined && !["title", "body", "caption", "result", "hero"].includes(b.style)) return `unknown text style "${b.style}"`;
        break;
      case "status":
        if (!str(b.text, 200)) return "status block needs text";
        break;
      case "image":
        if (typeof b.image !== "object" || b.image === null || typeof b.image.id !== "string") return "image block needs an image handle";
        break;
      case "list":
        if (!Array.isArray(b.items) || b.items.length > SCREEN_LIMITS.items) return "list has too many items";
        if (b.items.some((i: any) => typeof i !== "object" || i === null || !str(i.title, 500) || !opt(i.subtitle, 500) || !opt(i.id, 40) || !opt(i.trailing, 40) || !opt(i.remove, 40))) return "list items need a title";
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
      case "messages":
        if (!Array.isArray(b.items) || b.items.length > SCREEN_LIMITS.items) return "messages has too many items";
        if (b.items.some((i: any) => typeof i !== "object" || i === null || !["user", "assistant"].includes(i.role) || !str(i.text, SCREEN_LIMITS.text) || !opt(i.note, 200))) return "each message needs a role and text";
        for (const i of b.items as any[]) {
          if (i.sources !== undefined && (!Array.isArray(i.sources) || i.sources.length > 8 || i.sources.some((x: any) => typeof x !== "object" || x === null || !str(x.title, 200) || !str(x.url, 500) || !/^https:\/\//.test(x.url)))) return "message sources need a title and an https address";
          if (i.attachments !== undefined && (!Array.isArray(i.attachments) || i.attachments.length > ATTACH_LIMITS.count || i.attachments.some((x: any) => typeof x !== "object" || x === null || !str(x.name, 120) || (x.image !== undefined && (typeof x.image !== "object" || x.image === null || typeof x.image.id !== "string"))))) return "message attachments need a name";
          if (i.actions !== undefined && (!Array.isArray(i.actions) || i.actions.length > 3 || i.actions.some((x: any) => typeof x !== "object" || x === null || !str(x.id, 40) || !str(x.label, 40)))) return "message actions need an id and a label";
        }
        break;
      case "input":
        if (!str(b.id, 40) || !opt(b.placeholder, SCREEN_LIMITS.label) || !opt(b.label, 20)) return "input needs an id";
        break;
      default:
        return `unknown block type "${b.type}"`;
    }
  }
  if ((s.blocks as any[]).filter((b) => b.type === "input").length > 1) return "a screen can have one input";
  return null;
}

/** True if the screen has controls that report back through `ui.action`. */
export function screenIsInteractive(screen: Screen): boolean {
  return !!screen.back || !!screen.toolbar?.length || screen.blocks.some((b) => b.type === "actions" || b.type === "choice" || b.type === "input" || (b.type === "list" && b.items.some((i) => i.id || i.remove)) || (b.type === "messages" && b.items.some((i) => i.actions?.length)));
}

