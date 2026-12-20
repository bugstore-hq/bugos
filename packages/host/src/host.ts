// BugOSHost wires the core services together: devices, events, permissions, apps, AI and storage.
import { EventEmitter } from "node:events";
import { randomUUID } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync, readdirSync, rmSync } from "node:fs";
import { join } from "node:path";
import { BugOSError, INPUT_EVENTS, SDK_VERSION, screenProblem, screenIsInteractive, settingProblem } from "@bugos/protocol";
import type { AppManifest, AICapability, Transport, Screen, Setting } from "@bugos/protocol";
import { readPackage } from "@bugos/app-bundler";
import { EventBus } from "./event-bus.ts";
import { PermissionManager } from "./permissions.ts";
import { DeviceManager } from "./devices.ts";
import type { ProtocolDevice } from "./devices.ts";
import { StorageManager } from "./storage.ts";
import { AIEngine } from "./ai-engine.ts";
import type { Media } from "./ai-engine.ts";
import { Sandbox } from "./runtime.ts";

export type AppState = "Validated" | "Ready" | "Starting" | "Running" | "Stopped" | "Crashed";
export type Trust = "trusted" | "untrusted" | "unsigned";

interface AppRecord {
  manifest: AppManifest;
  dir: string;
  state: AppState;
  trust: Trust;
  error?: string;
  sandbox?: Sandbox;
  card?: unknown;
  /** The app's current screen, as stored: image blocks carry their pixels as a data URL. */
  screen?: StoredScreen;
  startedAt?: number;
  starting?: Promise<void>;
}

type StoredBlock = Exclude<Screen["blocks"][number], { type: "image" }> | { type: "image"; src: string };
export interface StoredScreen {
  title?: string;
  blocks: StoredBlock[];
}

interface StoredMedia extends Media {
  owner: string;
  kind: "image" | "audio";
  expires: number;
}

export interface LogEntry {
  ts: number;
  level: "debug" | "info" | "warn" | "error";
  source: string;
  message: string;
}

export interface ActivityEntry {
  ts: number;
  appId: string;
  kind: "camera" | "microphone" | "speak" | "inference" | "network";
  deviceId?: string;
  detail?: string;
}

export interface HostOptions {
  dataDir: string;
  /** Allows unsigned packages and packages signed by unknown keys. */
  developerMode?: boolean;
  /** Public keys (base64 SPKI) whose packages are trusted. */
  trustedKeys?: string[];
  watchdogMs?: number;
}

const MEDIA_TTL_MS = 2 * 60 * 1000;
const fail = (code: ConstructorParameters<typeof BugOSError>[0], msg: string) => new BugOSError(code, msg);

export class BugOSHost extends EventEmitter {
  readonly devices = new DeviceManager();
  readonly bus = new EventBus();
  readonly permissions = new PermissionManager();
  readonly ai = new AIEngine();
  readonly storage: StorageManager;
  readonly apps = new Map<string, AppRecord>();
  readonly logs: LogEntry[] = [];
  readonly activity: ActivityEntry[] = [];
  readonly notifications: { ts: number; appId: string; title: string; body?: string }[] = [];
  developerMode: boolean;
  activeAppId: string | null = null;
  private opts: HostOptions;
  private trustedKeys: Set<string>;
  private reviewed = new Set<string>();
  private media = new Map<string, StoredMedia>();
  private focus = new Map<string, string>(); // appId → device the user last used with it
  private settings: Record<string, Record<string, unknown>> = {}; // appId → values the user or app changed
  private sweeper: NodeJS.Timeout;

  constructor(opts: HostOptions) {
    super();
    this.opts = opts;
    this.developerMode = opts.developerMode ?? false;
    this.trustedKeys = new Set(opts.trustedKeys ?? []);
    mkdirSync(join(opts.dataDir, "apps"), { recursive: true });
    this.storage = new StorageManager(join(opts.dataDir, "storage"));

    const statePath = join(opts.dataDir, "state.json");
    if (existsSync(statePath)) {
      const s = JSON.parse(readFileSync(statePath, "utf8"));
      this.permissions.load(s.grants ?? {});
      this.reviewed = new Set(s.reviewed ?? []);
      this.activeAppId = s.activeAppId ?? null;
      this.settings = s.settings ?? {};
    }
    for (const id of readdirSync(join(opts.dataDir, "apps"))) {
      try {
        const dir = join(opts.dataDir, "apps", id);
        const pkg = readPackage(readFileSync(join(dir, "package.bug")));
        this.apps.set(id, { manifest: pkg.manifest, dir, trust: this.trustOf(pkg.signer), state: this.reviewed.has(id) ? "Ready" : "Validated" });
      } catch (e) {
        this.log("warn", "apps", `Skipping damaged app ${id}: ${(e as Error).message}`);
      }
    }
    if (this.activeAppId && !this.apps.has(this.activeAppId)) this.activeAppId = null;

    this.permissions.onChange = () => (this.persist(), this.changed());
    this.permissions.onRevoke = (appId, permission) => {
      this.log("info", "permissions", `${permission} revoked for ${appId}`);
      this.bus.publish("permission.revoked", { permission }, appId);
    };
    this.bus.filter = (appId, event) => this.apps.get(appId)?.manifest.events.includes(event as never) ?? false;
    this.devices.onConnection = (d, connected) => {
      this.log("info", "devices", `${d.info.name} ${connected ? "connected" : "disconnected"}`);
      this.bus.publish(connected ? "device.connected" : "device.disconnected", { deviceId: d.info.deviceId, deviceType: d.info.deviceType });
      this.changed();
    };
    this.devices.onEvent = (d, event, payload) => void this.onDeviceEvent(d, event, payload);
    this.ai.onInference = (i) => {
      this.activity.push({ ts: Date.now(), appId: i.owner, kind: "inference", detail: `${i.capability} on ${i.model}, ${i.ms} ms${i.ok ? "" : ", failed"}` });
      this.log("debug", "ai", `${i.capability} for ${i.owner} on ${i.model}: ${i.ms} ms${i.ok ? "" : " (failed)"}`);
    };
    this.sweeper = setInterval(() => this.sweepMedia(), 15000);
    this.sweeper.unref();
  }

  // ----- diagnostics --------------------------------------------------------------------------

  log(level: LogEntry["level"], source: string, message: string) {
    const entry = { ts: Date.now(), level, source, message };
    this.logs.push(entry);
    if (this.logs.length > 500) this.logs.shift();
    this.emit("log", entry);
  }

  private changed() {
    this.emit("change");
  }

  private persist() {
    writeFileSync(
      join(this.opts.dataDir, "state.json"),
      JSON.stringify({ grants: this.permissions.toJSON(), reviewed: [...this.reviewed], activeAppId: this.activeAppId, settings: this.settings }, null, 2),
    );
  }

  private note(entry: Omit<ActivityEntry, "ts">) {
    this.activity.push({ ts: Date.now(), ...entry });
    if (this.activity.length > 200) this.activity.shift();
    this.changed();
  }

  // ----- devices ------------------------------------------------------------------------------

  pairDevice(transport: Transport): Promise<ProtocolDevice> {
    return this.devices.pair(transport);
  }

  private async onDeviceEvent(d: ProtocolDevice, event: string, payload: Record<string, unknown>) {
    if (event === "button") {
      const kind = ["single", "double", "long"].includes(payload.kind as string) ? payload.kind : "single";
      this.log("debug", "devices", `${d.info.name}: ${kind} press`);
      await this.sendInput("button.pressed", { deviceId: d.info.deviceId, deviceType: d.info.deviceType, kind }, d.info.deviceId);
    } else if (event === "battery") {
      const before = d.info.battery.level;
      d.info.battery = { level: Number(payload.level), charging: !!payload.charging };
      if (before > 15 && d.info.battery.level <= 15) {
        this.log("warn", "devices", `${d.info.name} battery low (${d.info.battery.level}%)`);
        this.bus.publish("device.battery.low", { deviceId: d.info.deviceId, level: d.info.battery.level });
      }
      this.changed();
    } else if (event === "indicator") {
      d.recording = !!payload.recording;
      this.changed();
    } else if (event === "motion") {
      this.bus.publish("motion.detected", { deviceId: d.info.deviceId });
    }
  }

  /** Input events go to the active app only, starting it if needed. */
  private async sendInput(event: string, payload: unknown, deviceId?: string) {
    const id = this.activeAppId;
    const app = id ? this.apps.get(id) : undefined;
    if (!id || !app) return void this.log("info", "events", `${event} ignored: no active app`);
    try {
      if (app.state !== "Running") await this.startApp(id);
    } catch (e) {
      return void this.log("warn", "events", `${event} not delivered: ${(e as Error).message}`);
    }
    if (deviceId) this.focus.set(id, deviceId);
    this.bus.publish(event, payload, id);
  }

  // ----- applications -------------------------------------------------------------------------

  private trustOf(signer: string | null): Trust {
    return signer === null ? "unsigned" : this.trustedKeys.has(signer) ? "trusted" : "untrusted";
  }

  private app(appId: string): AppRecord {
    const app = this.apps.get(appId);
    if (!app) throw fail("INVALID_REQUEST", `App ${appId} is not installed`);
    return app;
  }

  /** Validates and installs a .bug package. Installing over an existing app updates it. */
  async installApp(bytes: Uint8Array): Promise<AppManifest> {
    const pkg = readPackage(bytes); // paths, sizes, manifest, SDK compatibility and signature
    const trust = this.trustOf(pkg.signer);
    if (trust !== "trusted" && !this.developerMode)
      throw fail("INVALID_PACKAGE", `Package is ${trust}; only packages signed by a trusted key can be installed outside developer mode`);
    const id = pkg.manifest.id;
    const previous = this.apps.get(id);
    if (previous) await this.stopApp(id);
    const dir = join(this.opts.dataDir, "apps", id);
    mkdirSync(dir, { recursive: true });
    writeFileSync(join(dir, "package.bug"), bytes);
    // An update keeps only the grants the new version still asks for.
    for (const p of this.permissions.list(id)) if (!pkg.manifest.permissions.includes(p as never)) this.permissions.revoke(id, p);
    const needsReview = pkg.manifest.permissions.some((p) => !previous?.manifest.permissions.includes(p));
    if (needsReview && pkg.manifest.permissions.length) this.reviewed.delete(id);
    else this.reviewed.add(id);
    this.apps.set(id, { manifest: pkg.manifest, dir, trust, state: this.reviewed.has(id) ? "Ready" : "Validated" });
    // An update keeps the settings that still exist and are still valid.
    const kept: Record<string, unknown> = {};
    for (const st of pkg.manifest.settings ?? []) {
      const v = this.settings[id]?.[st.key];
      if (v !== undefined && !settingProblem(st, v)) kept[st.key] = v;
    }
    if (Object.keys(kept).length) this.settings[id] = kept;
    else delete this.settings[id];
    this.activeAppId ??= id;
    this.persist();
    this.log("info", "apps", `Installed ${pkg.manifest.name} ${pkg.manifest.version} (${trust})`);
    for (const c of pkg.manifest.requirements.ai) if (!this.ai.supports(c)) this.log("warn", "apps", `${pkg.manifest.name} needs ${c}, but no installed model provides it`);
    this.changed();
    return pkg.manifest;
  }

  /** The user's answer to the permission prompt. Pass "all" or the subset they allowed. */
  grant(appId: string, permissions: string[] | "all") {
    const app = this.app(appId);
    const wanted = permissions === "all" ? app.manifest.permissions : permissions;
    for (const p of wanted) {
      if (!app.manifest.permissions.includes(p as never)) throw fail("INVALID_REQUEST", `${appId} did not declare "${p}"`);
      this.permissions.grant(appId, p);
    }
    this.reviewed.add(appId);
    if (app.state === "Validated") app.state = "Ready";
    this.persist();
    this.changed();
  }

  revoke(appId: string, permission: string) {
    this.app(appId);
    this.permissions.revoke(appId, permission);
  }

  setActiveApp(appId: string | null) {
    if (appId) this.app(appId);
    this.activeAppId = appId;
    this.persist();
    this.changed();
  }

  startApp(appId: string): Promise<void> {
    const app = this.app(appId);
    if (app.state === "Running") return Promise.resolve();
    if (app.starting) return app.starting;
    app.starting = this.doStart(appId, app).finally(() => (app.starting = undefined));
    return app.starting;
  }

  private async doStart(appId: string, app: AppRecord) {
    if (app.state === "Validated") throw fail("PERMISSION_DENIED", `${app.manifest.name} is waiting for its permissions to be reviewed`);
    for (const c of app.manifest.requirements.capabilities)
      if (!this.devices.provides(c)) throw fail("CAPABILITY_UNAVAILABLE", `${app.manifest.name} needs ${c}, and no connected device provides it`);
    const pkg = readPackage(readFileSync(join(app.dir, "package.bug"))); // integrity re-checked on every start
    app.state = "Starting";
    app.error = undefined;
    this.changed();
    const sandbox = new Sandbox({
      info: { id: appId, name: app.manifest.name, version: app.manifest.version },
      code: pkg.files["main.js"].toString("utf8"),
      memoryMB: app.manifest.resources.memoryMB,
      watchdogMs: this.opts.watchdogMs,
      onCall: (method, args) => this.call(appId, method, args),
      onExit: (reason) => {
        if (app.sandbox !== sandbox) return;
        this.release(appId, app);
        app.state = reason ? "Crashed" : "Stopped";
        app.error = reason ?? undefined;
        if (reason) this.log("error", appId, `${app.manifest.name} stopped: ${reason}`);
        this.emit("app.stopped", appId);
        this.changed();
      },
    });
    app.sandbox = sandbox;
    try {
      await sandbox.start();
    } catch (e) {
      sandbox.kill((e as Error).message);
      throw e;
    }
    app.state = "Running";
    app.startedAt = Date.now();
    this.log("info", "apps", `${app.manifest.name} started`);
    this.emit("app.started", appId);
    this.changed();
  }

  /** Releases everything an app holds. Runs on stop and on crash. */
  private release(appId: string, app: AppRecord) {
    this.bus.unsubscribeAll(appId);
    this.ai.cancelOwner(appId);
    for (const [id, m] of this.media) if (m.owner === appId) this.media.delete(id);
    this.focus.delete(appId);
    app.sandbox = undefined;
    app.card = undefined;
    app.screen = undefined;
  }

  async stopApp(appId: string) {
    const app = this.app(appId);
    if (!app.sandbox) return;
    await app.sandbox.stop();
    this.log("info", "apps", `${app.manifest.name} stopped`);
  }

  async uninstallApp(appId: string) {
    const app = this.app(appId);
    app.sandbox?.kill(null);
    this.release(appId, app);
    this.apps.delete(appId);
    this.permissions.revokeAll(appId);
    this.reviewed.delete(appId);
    delete this.settings[appId];
    this.storage.clear(appId);
    rmSync(app.dir, { recursive: true, force: true });
    if (this.activeAppId === appId) this.activeAppId = null;
    this.persist();
    this.log("info", "apps", `Removed ${app.manifest.name}`);
    this.changed();
  }

  /** SEC-009: stop every app and every inference immediately. */
  emergencyStop() {
    this.ai.cancelAll();
    for (const app of this.apps.values()) app.sandbox?.kill(null);
    this.media.clear();
    this.log("warn", "system", "Emergency stop: all apps and inference stopped");
    this.changed();
  }

  /** A tap on a button, or a pick in a choice, on an app's screen (or a legacy card action). */
  async uiAction(appId: string, actionId: string, value?: string) {
    const app = this.app(appId);
    const card = app.card as { actions?: { id: string }[] } | undefined;
    const blocks = app.screen?.blocks ?? [];
    const button = blocks.some((b) => b.type === "actions" && b.items.some((i) => i.id === actionId)) || !!card?.actions?.some((a) => a.id === actionId);
    const choice = blocks.find((b) => b.type === "choice" && b.id === actionId) as Extract<StoredBlock, { type: "choice" }> | undefined;
    if (choice) {
      if (typeof value !== "string" || !choice.options.some((o) => o.value === value)) throw fail("INVALID_REQUEST", "Not one of the options");
      return void this.bus.publish("ui.action", { actionId, value }, appId);
    }
    if (!button) throw fail("INVALID_REQUEST", "Unknown action");
    this.bus.publish("ui.action", { actionId }, appId);
  }

  // ----- app settings -------------------------------------------------------------------------

  private setting(app: AppRecord, key: unknown): Setting {
    const st = typeof key === "string" ? app.manifest.settings?.find((x) => x.key === key) : undefined;
    if (!st) throw fail("INVALID_REQUEST", `"${String(key).slice(0, 40)}" is not a setting this app declares`);
    return st;
  }

  private settingValues(app: AppRecord): Record<string, unknown> {
    const saved = this.settings[app.manifest.id] ?? {};
    return Object.fromEntries((app.manifest.settings ?? []).map((st) => [st.key, saved[st.key] ?? st.default]));
  }

  /** Change one of an app's settings, from the user's side or the app's own. The app hears about it. */
  setSetting(appId: string, key: string, value: unknown) {
    const app = this.app(appId);
    const st = this.setting(app, key);
    const why = settingProblem(st, value);
    if (why) throw fail("INVALID_REQUEST", `${st.label} ${why}`);
    if (this.settingValues(app)[key] === value) return;
    (this.settings[appId] ??= {})[key] = value;
    this.persist();
    this.bus.publish("settings.changed", { key, value }, appId);
    this.changed();
  }

  async shutdown() {
    clearInterval(this.sweeper);
    await Promise.all([...this.apps.keys()].map((id) => this.stopApp(id)));
  }

  // ----- media --------------------------------------------------------------------------------

  private putMedia(owner: string, kind: "image" | "audio", bytes: Buffer, mime: string): string {
    const id = `${kind}_${randomUUID()}`;
    this.media.set(id, { owner, kind, bytes, mime, expires: Date.now() + MEDIA_TTL_MS });
    return id;
  }

  /** Handles are only valid for the app that captured them (no cross-app leakage). */
  private getMedia(owner: string, ref: any, kind: "image" | "audio"): Media {
    const m = ref && typeof ref.id === "string" ? this.media.get(ref.id) : undefined;
    if (!m || m.owner !== owner || m.kind !== kind || m.expires < Date.now())
      throw fail("INVALID_REQUEST", `Not a valid ${kind} handle (handles expire after two minutes)`);
    return { bytes: m.bytes, mime: m.mime };
  }

  /** SEC-007: temporary media is discarded. */
  private sweepMedia() {
    const now = Date.now();
    for (const [id, m] of this.media) if (m.expires < now) this.media.delete(id);
  }

  // ----- host API -----------------------------------------------------------------------------

  private infer<T>(appId: string, capability: AICapability, input: unknown): Promise<T> {
    return this.ai.request<T>(capability, input, { owner: appId, priority: appId === this.activeAppId ? 10 : 0 });
  }

  /** Every call an app makes lands here. Permissions are checked against current grants each time. */
  async call(appId: string, method: string, args: unknown[]): Promise<unknown> {
    const app = this.app(appId);
    const need = (p: string) => this.permissions.check(appId, p);
    const a0 = (args[0] ?? {}) as Record<string, any>;
    const route = (capability: string, preferred?: unknown) =>
      this.devices.resolve(capability, { preferred: typeof preferred === "string" ? preferred : undefined, focus: this.focus.get(appId) });
    const str = (v: unknown, name: string, max = 20000) => {
      if (typeof v !== "string" || !v.length || v.length > max) throw fail("INVALID_REQUEST", `${name} must be a non-empty string`);
      return v;
    };

    switch (method) {
      case "log":
        return void this.log((["debug", "info", "warn", "error"].includes(a0 as any) ? a0 : "info") as any, appId, String(args[1] ?? "").slice(0, 2000));

      case "events.subscribe": {
        const event = str(args[0], "event", 100);
        if (!app.manifest.events.includes(event as never)) throw fail("PERMISSION_DENIED", `"${event}" is not declared in the manifest's events`);
        const inputOnly = INPUT_EVENTS.includes(event);
        return void this.bus.subscribe(appId, event, (name, payload) => {
          if (inputOnly && this.activeAppId !== appId) return;
          if (!app.sandbox?.deliver(name, payload)) this.log("warn", appId, `${name} dropped: app is not keeping up`);
        });
      }

      case "device.list":
        return [...this.devices.devices.values()].map((d) => ({
          id: d.info.deviceId,
          name: d.info.name,
          type: d.info.deviceType,
          connected: d.connected,
          battery: d.info.battery.level,
          capabilities: d.info.capabilities,
        }));

      case "camera.capture": {
        need("camera.capture");
        const d = route("camera.capture", a0.device);
        const r = await d.request("camera.capture", { resolution: a0.resolution ?? "640x480", quality: a0.quality ?? 80 });
        const bytes = Buffer.from(String(r.data), "base64");
        const mime = String(r.mime ?? "image/jpeg");
        this.note({ appId, kind: "camera", deviceId: d.info.deviceId });
        return { kind: "image", id: this.putMedia(appId, "image", bytes, mime), mime, size: bytes.length, deviceId: d.info.deviceId };
      }

      case "microphone.record": {
        need("microphone.record");
        const d = route("microphone.record", a0.device);
        const durationMs = Math.min(15000, Math.max(250, Number(a0.durationMs) || 4000));
        const r = await d.request("microphone.record", { durationMs }, durationMs + 8000);
        const bytes = Buffer.from(String(r.data), "base64");
        const mime = String(r.mime ?? "audio/wav");
        this.note({ appId, kind: "microphone", deviceId: d.info.deviceId });
        return { kind: "audio", id: this.putMedia(appId, "audio", bytes, mime), mime, size: bytes.length, durationMs: Number(r.durationMs ?? durationMs), deviceId: d.info.deviceId };
      }

      case "audio.speak": {
        need("audio.speak");
        const text = str(args[0], "text", 4000);
        const d = route("speaker", (args[1] as any)?.device);
        await d.request("audio.play", { text });
        this.note({ appId, kind: "speak", deviceId: d.info.deviceId });
        this.emit("speak", { appId, deviceId: d.info.deviceId, text });
        return;
      }

      case "haptics.vibrate":
        need("haptics");
        return void (await route("haptics", a0.device).request("haptic.trigger", {}));

      case "ai.chat":
        need("ai.text");
        return this.infer(appId, "text.chat", { prompt: str(a0.prompt, "prompt"), system: a0.system });
      case "ai.translate":
        need("ai.text");
        return this.infer(appId, "text.translate", { text: str(a0.text, "text"), to: str(a0.to, "to", 20), from: a0.from });
      case "ai.embed":
        need("ai.embed");
        return this.infer(appId, "text.embed", { text: str(a0.text, "text") });
      case "ai.vision.analyze":
        need("ai.vision");
        return this.infer(appId, "vision.analyze", { image: this.getMedia(appId, a0.image, "image"), prompt: str(a0.prompt, "prompt") });
      case "ai.vision.ocr":
        need("ai.vision");
        return this.infer(appId, "vision.ocr", { image: this.getMedia(appId, a0.image, "image") });
      case "ai.speech.transcribe":
        need("ai.speech");
        return this.infer(appId, "speech.transcribe", { audio: this.getMedia(appId, a0.audio, "audio"), language: a0.language ?? "auto" });

      case "storage.get":
        need("storage.private");
        return this.storage.get(appId, str(args[0], "key", 200));
      case "storage.set":
        need("storage.private");
        return this.storage.set(appId, str(args[0], "key", 200), args[1]);
      case "storage.delete":
        need("storage.private");
        return this.storage.delete(appId, str(args[0], "key", 200));
      case "storage.keys":
        need("storage.private");
        return this.storage.keys(appId);

      case "notifications.show": {
        need("notifications");
        const n = { ts: Date.now(), appId, title: str(a0.title, "title", 100), body: a0.body ? String(a0.body).slice(0, 500) : undefined };
        this.notifications.push(n);
        if (this.notifications.length > 50) this.notifications.shift();
        this.emit("notification", n);
        return void this.changed();
      }

      case "ui.show": {
        const actions = Array.isArray(a0.actions) ? a0.actions.slice(0, 6).map((x: any) => ({ id: String(x.id).slice(0, 40), label: String(x.label).slice(0, 40) })) : [];
        if (actions.length && !app.manifest.events.includes("ui.action")) throw fail("PERMISSION_DENIED", 'Cards with actions need "ui.action" in the manifest\'s events');
        app.card = {
          title: str(a0.title, "title", 100),
          body: a0.body ? String(a0.body).slice(0, 2000) : undefined,
          items: Array.isArray(a0.items) ? a0.items.slice(0, 20).map((x: unknown) => String(x).slice(0, 300)) : undefined,
          actions,
        };
        app.screen = undefined;
        return void this.changed();
      }

      case "ui.render": {
        const why = screenProblem(args[0]);
        if (why) throw fail("INVALID_REQUEST", `Invalid screen: ${why}`);
        const screen = args[0] as Screen;
        if (screenIsInteractive(screen) && !app.manifest.events.includes("ui.action"))
          throw fail("PERMISSION_DENIED", 'Screens with buttons or choices need "ui.action" in the manifest\'s events');
        // Copy only known fields, and turn image handles into pixels so the screen outlives the handle.
        const blocks = screen.blocks.map((b): StoredBlock => {
          switch (b.type) {
            case "camera":
              return { type: "camera" };
            case "trigger":
              return { type: "trigger", label: b.label, hints: b.hints };
            case "text":
              return { type: "text", text: b.text, style: b.style };
            case "status":
              return { type: "status", text: b.text, busy: !!b.busy };
            case "image": {
              const m = this.getMedia(appId, b.image, "image");
              return { type: "image", src: `data:${m.mime};base64,${Buffer.from(m.bytes).toString("base64")}` };
            }
            case "list":
              return { type: "list", items: b.items.map((i) => ({ title: i.title, subtitle: i.subtitle })) };
            case "actions":
              return { type: "actions", items: b.items.map((i) => ({ id: i.id, label: i.label, style: i.style === "secondary" ? "secondary" : "primary" })) };
            case "choice":
              return { type: "choice", id: b.id, label: b.label, value: b.value, options: b.options.map((o) => ({ value: o.value, label: o.label })) };
          }
        });
        app.screen = { title: screen.title, blocks };
        app.card = undefined;
        return void this.changed();
      }

      case "settings.get":
        return this.settingValues(app)[this.setting(app, args[0]).key];
      case "settings.all":
        return this.settingValues(app);
      case "settings.set":
        return void this.setSetting(appId, this.setting(app, args[0]).key, args[1]);

      case "network.fetch": {
        need("network"); // SEC-006: default-deny
        if (this.ai.offlineMode) throw fail("OFFLINE_REQUIRED", "BugOS is in offline mode");
        const url = new URL(str(args[0], "url", 2000));
        if (url.protocol !== "https:") throw fail("INVALID_REQUEST", "Only https:// requests are allowed");
        const init = (args[1] ?? {}) as Record<string, any>;
        const res = await fetch(url, { method: init.method, headers: init.headers, body: init.body, signal: AbortSignal.timeout(15000) });
        this.note({ appId, kind: "network", detail: url.host });
        return { status: res.status, body: (await res.text()).slice(0, 1_000_000) };
      }

      default:
        throw fail("INVALID_REQUEST", `Unknown API "${method}"`);
    }
  }

  // ----- state for the phone UI and CLI -------------------------------------------------------

  snapshot() {
    return {
      sdkVersion: SDK_VERSION,
      developerMode: this.developerMode,
      offlineMode: this.ai.offlineMode,
      activeAppId: this.activeAppId,
      devices: [...this.devices.devices.values()].map((d) => ({ ...d.info, connected: d.connected, recording: d.recording })),
      apps: [...this.apps.values()].map((a) => ({
        id: a.manifest.id,
        name: a.manifest.name,
        description: a.manifest.description,
        version: a.manifest.version,
        author: a.manifest.author,
        state: a.state,
        error: a.error,
        trust: a.trust,
        permissions: a.manifest.permissions.map((p) => ({ name: p, granted: this.permissions.has(a.manifest.id, p) })),
        requirements: a.manifest.requirements,
        resources: a.manifest.resources,
        storageBytes: this.storage.bytesUsed(a.manifest.id),
        card: a.card ?? null,
        screen: a.screen ?? null,
        settings: (a.manifest.settings ?? []).map((st) => ({ ...st, value: this.settingValues(a)[st.key] })),
        icon: a.manifest.icon ?? null,
        setup: a.manifest.setup ?? null,
      })),
      models: this.ai.models.map(({ options: _options, ...m }) => m),
      activity: this.activity.slice(-40),
      audit: this.permissions.audit.slice(-40),
      notifications: this.notifications.slice(-10),
    };
  }
}
