// OS-001 Device Manager and OS-002 Hardware Abstraction.
// Every device — a Beetle, the phone itself, anything else — is a peer that advertises capabilities
// over the Device Protocol. Apps ask for a capability; this module picks the device.
import { randomUUID } from "node:crypto";
import { BugOSError, PROTOCOL_VERSION, hasCapability, validateMessage } from "@bugos/protocol";
import type { DeviceInfo, Transport, Message, ErrorCode } from "@bugos/protocol";

type Pending = { resolve: (v: Record<string, unknown>) => void; reject: (e: Error) => void; timer: NodeJS.Timeout };

export class ProtocolDevice {
  info: DeviceInfo;
  connected = true;
  recording = false;
  private transport: Transport;
  private pending = new Map<string, Pending>();

  constructor(info: DeviceInfo, transport: Transport) {
    this.info = info;
    this.transport = transport;
  }

  attach(transport: Transport) {
    this.transport = transport;
    this.connected = true;
  }

  request(action: string, payload: Record<string, unknown> = {}, timeoutMs = 8000): Promise<Record<string, unknown>> {
    if (!this.connected) return Promise.reject(new BugOSError("DEVICE_DISCONNECTED", `${this.info.name} is not connected`));
    return sendCommand(this.transport, this.pending, this.info.deviceId, action, payload, timeoutMs);
  }

  handleResponse(msg: Message) {
    if (msg.type === "response") settle(this.pending, msg);
  }

  markDisconnected() {
    this.connected = false;
    this.recording = false;
    for (const p of this.pending.values()) {
      clearTimeout(p.timer);
      p.reject(new BugOSError("DEVICE_DISCONNECTED", `${this.info.name} disconnected`));
    }
    this.pending.clear();
  }
}

function sendCommand(t: Transport, pending: Map<string, Pending>, deviceId: string, action: string, payload: Record<string, unknown>, timeoutMs: number) {
  return new Promise<Record<string, unknown>>((resolve, reject) => {
    const requestId = `req_${randomUUID()}`;
    const timer = setTimeout(() => {
      pending.delete(requestId);
      reject(new BugOSError("TIMEOUT", `${action} timed out`));
    }, timeoutMs);
    pending.set(requestId, { resolve, reject, timer });
    t.send({ protocolVersion: PROTOCOL_VERSION, requestId, deviceId, type: "command", action, payload });
  });
}

function settle(pending: Map<string, Pending>, msg: Extract<Message, { type: "response" }>) {
  const p = pending.get(msg.requestId);
  if (!p) return;
  pending.delete(msg.requestId);
  clearTimeout(p.timer);
  if (msg.ok) p.resolve(msg.payload ?? {});
  else p.reject(new BugOSError((msg.error?.code ?? "INVALID_REQUEST") as ErrorCode, msg.error?.message));
}

export interface ResolveOptions {
  /** Device the app explicitly asked for. */
  preferred?: string;
  /** Device the user last interacted with for this app. */
  focus?: string;
}

export class DeviceManager {
  devices = new Map<string, ProtocolDevice>();
  onEvent: (device: ProtocolDevice, event: string, payload: Record<string, unknown>) => void = () => {};
  onConnection: (device: ProtocolDevice, connected: boolean) => void = () => {};

  /** Handshake with a new peer: ask who it is and what it can do, then register it. */
  async pair(transport: Transport): Promise<ProtocolDevice> {
    const pending = new Map<string, Pending>();
    let device: ProtocolDevice | undefined;
    transport.onMessage((raw) => {
      let msg: Message;
      try {
        msg = validateMessage(raw);
      } catch {
        return; // FW-007: invalid messages are dropped, not fatal
      }
      if (msg.type === "response") {
        if (pending.has(msg.requestId)) settle(pending, msg);
        else device?.handleResponse(msg);
      } else if (msg.type === "event" && device && msg.deviceId === device.info.deviceId) {
        this.onEvent(device, msg.event, msg.payload ?? {});
      }
    });
    const info = (await sendCommand(transport, pending, "*", "device.info", {}, 5000)) as unknown as DeviceInfo;
    if (typeof info.deviceId !== "string" || typeof info.capabilities !== "object" || !info.battery)
      throw new BugOSError("INVALID_REQUEST", "Device sent an invalid identity");
    const existing = this.devices.get(info.deviceId);
    if (existing?.connected) throw new BugOSError("INVALID_REQUEST", `Device ${info.deviceId} is already connected`);
    if (existing) {
      existing.info = info;
      existing.attach(transport);
      device = existing;
    } else {
      device = new ProtocolDevice(info, transport);
      this.devices.set(info.deviceId, device);
    }
    const d = device;
    transport.onClose(() => {
      if (!d.connected) return;
      d.markDisconnected();
      this.onConnection(d, false);
    });
    this.onConnection(d, true);
    return d;
  }

  remove(deviceId: string) {
    this.devices.delete(deviceId);
  }

  /**
   * Pick the device for a capability. Order: the device the app named, then the device the user
   * just used, then any wearable, then the phone.
   */
  resolve(capability: string, opts: ResolveOptions = {}): ProtocolDevice {
    if (opts.preferred) {
      const d = this.devices.get(opts.preferred);
      if (!d || !hasCapability(d.info.capabilities, capability))
        throw new BugOSError("CAPABILITY_UNAVAILABLE", `Device "${opts.preferred}" does not provide ${capability}`);
      if (!d.connected) throw new BugOSError("DEVICE_DISCONNECTED", `${d.info.name} is not connected`);
      return d;
    }
    const all = [...this.devices.values()];
    const order = [
      ...all.filter((d) => d.info.deviceId === opts.focus),
      ...all.filter((d) => d.info.deviceType !== "phone"),
      ...all.filter((d) => d.info.deviceType === "phone"),
    ];
    const capable = order.filter((d) => hasCapability(d.info.capabilities, capability));
    const live = capable.find((d) => d.connected);
    if (live) return live;
    if (capable.length) throw new BugOSError("DEVICE_DISCONNECTED", `No connected device provides ${capability}`);
    throw new BugOSError("CAPABILITY_UNAVAILABLE", `No device provides ${capability}`);
  }

  provides(capability: string): boolean {
    return [...this.devices.values()].some((d) => d.connected && hasCapability(d.info.capabilities, capability));
  }
}
