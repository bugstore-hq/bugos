// @bugos/sdk — what a BugOS app sees.
// Apps are written against capabilities, never against a particular device: the same app runs
// on a Beetle, on the phone's own camera and microphone, or on any other compatible hardware.

import type { ErrorCode, EventName, DeviceType, Capabilities } from "@bugos/protocol";
import type { Screen, Attachment } from "@bugos/protocol";
export type { Attachment, ChatMessage } from "@bugos/protocol";
export type { ErrorCode, EventName, DeviceType, Capabilities, AppManifest, Permission, Screen, Block, Setting } from "@bugos/protocol";

/** Opaque handle to a captured image. Pixels stay inside BugOS; apps pass the handle to AI APIs. */
export interface ImageRef {
  kind: "image";
  id: string;
  mime: string;
  size: number;
  deviceId: string;
}
/** Opaque handle to a recorded audio clip. */
export interface AudioRef {
  kind: "audio";
  id: string;
  mime: string;
  size: number;
  durationMs: number;
  deviceId: string;
}

export interface DeviceSummary {
  id: string;
  name: string;
  type: DeviceType;
  connected: boolean;
  battery: number;
  capabilities: Capabilities;
}

export interface ButtonEvent {
  deviceId: string;
  deviceType: DeviceType;
  kind: "single" | "double" | "long";
}

export interface EventPayloads {
  "button.pressed": ButtonEvent;
  /** `value` is the picked option of a choice, or the text sent from an input. */
  "ui.action": { actionId: string; value?: string; attachments?: Attachment[] };
  "settings.changed": { key: string; value: unknown };
  "device.connected": { deviceId: string; deviceType: DeviceType };
  "device.disconnected": { deviceId: string; deviceType: DeviceType };
  "device.battery.low": { deviceId: string; level: number };
  "motion.detected": { deviceId: string };
  "permission.revoked": { permission: string };
}

/** A simple card. Prefer `ui.render` with a full screen. */
export interface Card {
  title: string;
  body?: string;
  items?: string[];
  actions?: { id: string; label: string }[];
}

/** Pick a specific device; otherwise BugOS routes to the device the user just interacted with. */
export interface DeviceOption {
  device?: string;
}

export interface AppContext {
  app: { id: string; name: string; version: string };
  log(...args: unknown[]): void;
  events: {
    on<E extends EventName>(event: E, handler: (payload: EventPayloads[E]) => void | Promise<void>): void;
  };
  device: {
    list(): Promise<DeviceSummary[]>;
  };
  camera: {
    capture(options?: DeviceOption & { resolution?: string; quality?: number }): Promise<ImageRef>;
  };
  microphone: {
    record(options?: DeviceOption & { durationMs?: number }): Promise<AudioRef>;
  };
  ai: {
    /** `model` picks one of `models()`; without it BugOS uses the user's preferred model. */
    /** `onText` is called with the answer so far as it is written, when the model can stream; the promise still resolves with the whole answer. */
    chat(request: { prompt: string; system?: string; model?: string; onText?: (soFar: string) => void }): Promise<{ text: string; model: string }>;
    /** The installed models that can chat. `offline` is false for a model that runs somewhere else. */
    models(): Promise<{ id: string; name: string; offline: boolean }[]>;
    translate(request: { text: string; to: string; from?: string }): Promise<{ text: string; from: string; to: string }>;
    embed(request: { text: string }): Promise<{ vector: number[] }>;
    vision: {
      analyze(request: { image: ImageRef; prompt: string }): Promise<{ text: string; confidence?: number }>;
      ocr(request: { image: ImageRef }): Promise<{ text: string }>;
    };
    speech: {
      transcribe(request: { audio: AudioRef; language?: string }): Promise<{ text: string; language: string }>;
      synthesize(request: { text: string } & DeviceOption): Promise<void>;
    };
  };
  audio: {
    speak(text: string, options?: DeviceOption): Promise<void>;
  };
  haptics: {
    vibrate(options?: DeviceOption): Promise<void>;
  };
  storage: {
    get<T = unknown>(key: string): Promise<T | undefined>;
    set(key: string, value: unknown): Promise<void>;
    delete(key: string): Promise<void>;
    keys(): Promise<string[]>;
  };
  notifications: {
    show(notification: { title: string; body?: string }): Promise<void>;
  };
  ui: {
    /** Replace the app's screen. BugOS draws it natively. */
    render(screen: Screen): Promise<void>;
    show(card: Card): Promise<void>;
  };
  /** The app's own settings, declared in the manifest and editable by the user in the app's settings page. */
  settings: {
    get<T = unknown>(key: string): Promise<T>;
    all(): Promise<Record<string, unknown>>;
    set(key: string, value: unknown): Promise<void>;
  };
  /**
   * Runs JavaScript in a fresh, isolated engine with no network, files, timers or BugOS APIs, and returns
   * the last expression's value as text. For code the app did not write, such as a model's.
   */
  code: {
    run(source: string): Promise<{ result: string }>;
  };
  /** Web search through the search service the user set up in BugOS. Needs the "network" permission. */
  web: {
    search(query: string): Promise<{ title: string; url: string; text: string }[]>;
  };
  network: {
    fetch(url: string, init?: { method?: string; headers?: Record<string, string>; body?: string }): Promise<{ status: number; body: string }>;
  };
}

export interface AppDefinition {
  onStart?(ctx: AppContext): void | Promise<void>;
  onStop?(ctx: AppContext): void | Promise<void>;
}

export function defineApp(app: AppDefinition): AppDefinition {
  return app;
}

/** Errors thrown by host APIs carry a `code`. */
export function errorCode(e: unknown): ErrorCode | undefined {
  return typeof e === "object" && e !== null && "code" in e ? ((e as { code: ErrorCode }).code) : undefined;
}

export { chatWithTools, webTools, codeTool, readPage, htmlToMarkdown, parseToolCall } from "./tools.ts";
export type { Tool, Step, Source, Page, ToolChatOptions } from "./tools.ts";
