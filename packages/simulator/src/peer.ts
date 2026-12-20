// Simulated devices. Each one plays the firmware side of the Device Protocol, so the host talks
// to it exactly as it would talk to real hardware.
import { EventEmitter } from "node:events";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { PROTOCOL_VERSION, createLoopback, hasCapability } from "@bugos/protocol";
import type { Capabilities, DeviceInfo, Message, Transport, ErrorCode } from "@bugos/protocol";
import { SIM_AUDIO_MARKER } from "@bugos/host";
import type { MockScene } from "@bugos/host";

export interface Scene extends MockScene {
  id: string;
  title: string;
  mime: string;
  bytes: Buffer;
}

export const FIXTURES_DIR = join(import.meta.dirname, "..", "fixtures", "scenes");

export function loadScenes(dir: string = FIXTURES_DIR): Scene[] {
  const list = JSON.parse(readFileSync(join(dir, "scenes.json"), "utf8")) as (Omit<Scene, "bytes" | "sha256" | "mime"> & { file: string })[];
  return list.map(({ file, ...s }) => {
    const bytes = readFileSync(join(dir, file));
    return { ...s, bytes, mime: file.endsWith(".png") ? "image/png" : file.endsWith(".svg") ? "image/svg+xml" : "image/jpeg", sha256: createHash("sha256").update(bytes).digest("hex") };
  });
}

export type Profile = "beetle" | "phone";

const PROFILES: Record<Profile, { type: DeviceInfo["deviceType"]; name: string; model: string; capabilities: Capabilities; latencyMs: number }> = {
  // The wearable: senses and signals, but has no speaker or screen.
  beetle: {
    type: "wearable",
    name: "Beetle",
    model: "Beetle Dev Kit (simulated)",
    latencyMs: 350,
    capabilities: {
      camera: { available: true, capture: true, streaming: false },
      microphone: { available: true, record: true, streaming: false },
      button: { available: true },
      led: { available: true },
      speaker: { available: false },
      haptics: { available: false },
      imu: { available: false },
    },
  },
  // The phone BugOS runs on is a device too: its own camera, mic, speaker and an on-screen button.
  phone: {
    type: "phone",
    name: "This phone",
    model: "Android phone (simulated)",
    latencyMs: 120,
    capabilities: {
      camera: { available: true, capture: true, streaming: false },
      microphone: { available: true, record: true, streaming: false },
      button: { available: true },
      speaker: { available: true },
      haptics: { available: true },
      display: { available: true },
      imu: { available: true },
    },
  },
};

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export class SimDevice extends EventEmitter {
  readonly profile: Profile;
  readonly info: DeviceInfo;
  connected = false;
  recording = false;
  led = "off";
  sceneId: string;
  utterance = "Where is the train station?";
  lastSpoken: string | null = null;
  spoken: string[] = [];
  latencyMs: number;
  /** Replaces the fixture camera, e.g. with a real webcam frame. */
  captureOverride: (() => Promise<{ bytes: Buffer; mime: string }>) | null = null;
  private scenes: Scene[];
  private link: Transport | null = null;

  constructor(profile: Profile, scenes: Scene[], opts: { id?: string; latencyMs?: number } = {}) {
    super();
    const p = PROFILES[profile];
    this.profile = profile;
    this.scenes = scenes;
    this.sceneId = scenes[0]?.id ?? "";
    this.latencyMs = opts.latencyMs ?? p.latencyMs;
    this.info = {
      deviceId: opts.id ?? (profile === "beetle" ? "beetle_001" : "phone_local"),
      deviceType: p.type,
      name: p.name,
      model: p.model,
      firmwareVersion: "0.1.0-sim",
      protocolVersion: PROTOCOL_VERSION,
      capabilities: p.capabilities,
      battery: { level: profile === "beetle" ? 82 : 64, charging: false },
    };
  }

  /** Powers the device on and returns the host's end of the link, ready for pairing. */
  connect(): Transport {
    const [hostSide, deviceSide] = createLoopback();
    this.link = deviceSide;
    this.connected = true;
    deviceSide.onMessage((m) => void this.onCommand(m));
    deviceSide.onClose(() => {
      this.connected = false;
      this.recording = false;
      this.link = null;
      this.emit("change");
    });
    this.emit("change");
    return hostSide;
  }

  disconnect() {
    this.link?.close();
  }

  private event(event: string, payload: Record<string, unknown>) {
    this.link?.send({ protocolVersion: PROTOCOL_VERSION, deviceId: this.info.deviceId, type: "event", event, payload, timestamp: Date.now() });
  }

  press(kind: "single" | "double" | "long" = "single") {
    if (this.connected) this.event("button", { kind });
  }

  setBattery(level: number) {
    this.info.battery.level = Math.max(0, Math.min(100, Math.round(level)));
    this.event("battery", { ...this.info.battery });
    this.emit("change");
  }

  setScene(id: string) {
    if (!this.scenes.some((s) => s.id === id)) throw new Error(`Unknown scene ${id}`);
    this.sceneId = id;
    this.emit("change");
  }

  /** FW-009: the indicator is driven here, by the device, whenever a sensor is live. Apps cannot turn it off. */
  private async whileRecording<T>(fn: () => Promise<T>): Promise<T> {
    this.recording = true;
    this.event("indicator", { recording: true });
    this.emit("change");
    try {
      return await fn();
    } finally {
      this.recording = false;
      this.event("indicator", { recording: false });
      this.emit("change");
    }
  }

  private async onCommand(msg: Message) {
    if (msg.type !== "command") return;
    const reply = (ok: boolean, payload?: Record<string, unknown>, error?: { code: ErrorCode; message: string }) =>
      this.link?.send({ protocolVersion: PROTOCOL_VERSION, requestId: msg.requestId, deviceId: this.info.deviceId, type: "response", ok, payload, error, timestamp: Date.now() });
    const caps = this.info.capabilities;
    const unsupported = () => reply(false, undefined, { code: "CAPABILITY_UNAVAILABLE", message: `${this.info.name} does not support ${msg.action}` });
    try {
      switch (msg.action) {
        case "device.info":
          return reply(true, this.info as unknown as Record<string, unknown>);
        case "battery.get":
          return reply(true, { ...this.info.battery });
        case "device.sleep":
          return reply(true, {});
        case "led.set":
          if (!hasCapability(caps, "led")) return unsupported();
          this.led = String(msg.payload.state ?? "off"); // status LED only; the recording indicator is separate
          this.emit("change");
          return reply(true, {});
        case "camera.capture": {
          if (!hasCapability(caps, "camera.capture")) return unsupported();
          const shot = await this.whileRecording(async () => {
            await sleep(this.latencyMs);
            if (this.captureOverride) return this.captureOverride();
            const s = this.scenes.find((x) => x.id === this.sceneId);
            if (!s) throw new Error("camera sensor error");
            return { bytes: s.bytes, mime: s.mime };
          });
          return reply(true, { mime: shot.mime, data: shot.bytes.toString("base64") });
        }
        case "microphone.record": {
          if (!hasCapability(caps, "microphone.record")) return unsupported();
          const durationMs = Number(msg.payload.durationMs) || 4000;
          const text = await this.whileRecording(async () => {
            await sleep(this.latencyMs * 3);
            return this.utterance;
          });
          return reply(true, { mime: "audio/x-bugos-sim", durationMs, sampleRate: 16000, data: Buffer.from(SIM_AUDIO_MARKER + text).toString("base64") });
        }
        case "audio.play":
          if (!hasCapability(caps, "speaker")) return unsupported();
          this.lastSpoken = String(msg.payload.text ?? "");
          this.spoken.push(this.lastSpoken);
          this.emit("speak", this.lastSpoken);
          return reply(true, {});
        case "haptic.trigger":
          if (!hasCapability(caps, "haptics")) return unsupported();
          this.emit("haptic");
          return reply(true, {});
        default:
          return reply(false, undefined, { code: "INVALID_REQUEST", message: `Unknown command ${msg.action}` });
      }
    } catch (e) {
      reply(false, undefined, { code: "INFERENCE_FAILED", message: (e as Error).message });
    }
  }

  snapshot() {
    return { id: this.info.deviceId, profile: this.profile, name: this.info.name, connected: this.connected, recording: this.recording, battery: this.info.battery.level, scene: this.sceneId, led: this.led, webcam: !!this.captureOverride };
  }
}
