// Plugin Runtime: one worker thread per app, with memory and execution limits and a message-only bridge.
import { Worker } from "node:worker_threads";
import { BugOSError } from "@bugos/protocol";

export const APP_GLOBAL = "__bugosApp";
const WORKER_URL = new URL("./sandbox-worker.ts", import.meta.url);
const MAX_INFLIGHT_EVENTS = 8;

export interface SandboxOptions {
  info: { id: string; name: string; version: string };
  code: string;
  memoryMB: number;
  /** Every host API call an app makes arrives here; the host checks permissions before acting. */
  onCall: (method: string, args: unknown[]) => Promise<unknown>;
  /** Called exactly once. `reason` is null for a clean stop. */
  onExit: (reason: string | null) => void;
  /** How long an app may block its thread before it is terminated. */
  watchdogMs?: number;
}

export class Sandbox {
  private worker: Worker;
  private opts: SandboxOptions;
  private inflight = 0;
  private lastPong = Date.now();
  private watchdog: NodeJS.Timeout | undefined;
  private reason: string | null = null;
  private exited = false;
  private waiters: { ready?: [() => void, (e: Error) => void]; stopped?: () => void } = {};

  constructor(opts: SandboxOptions) {
    this.opts = opts;
    this.worker = new Worker(WORKER_URL, {
      workerData: { code: opts.code, info: opts.info, appGlobal: APP_GLOBAL },
      resourceLimits: { maxOldGenerationSizeMb: Math.min(128, Math.max(16, opts.memoryMB)), maxYoungGenerationSizeMb: 8, stackSizeMb: 2 },
      env: {},
      stdout: true,
      stderr: true,
    });
    this.worker.on("message", (m) => this.onMessage(m));
    this.worker.on("error", (e: Error & { code?: string }) => {
      this.reason ??= e.code === "ERR_WORKER_OUT_OF_MEMORY" ? "memory limit exceeded" : `crashed: ${e.message}`;
    });
    this.worker.on("exit", () => {
      this.exited = true;
      clearInterval(this.watchdog);
      this.waiters.ready?.[1](new BugOSError("RESOURCE_LIMIT", this.reason ?? "app exited during start"));
      this.waiters.stopped?.();
      this.opts.onExit(this.reason);
    });
    const limit = opts.watchdogMs ?? 3000;
    this.watchdog = setInterval(() => {
      if (Date.now() - this.lastPong > limit) this.kill("unresponsive: execution time limit exceeded");
      else this.worker.postMessage({ t: "ping" });
    }, Math.min(1000, limit / 3));
  }

  private onMessage(m: any) {
    this.lastPong = Date.now();
    if (m.t === "call") {
      this.opts
        .onCall(String(m.method), Array.isArray(m.args) ? m.args : [])
        .then(
          (value) => ({ t: "reply", id: m.id, ok: true, value }),
          (e) => ({ t: "reply", id: m.id, ok: false, error: { code: e instanceof BugOSError ? e.code : "INVALID_REQUEST", message: e?.message ?? String(e) } }),
        )
        .then((reply) => {
          if (this.exited) return;
          try {
            this.worker.postMessage(reply);
          } catch {
            this.worker.postMessage({ t: "reply", id: m.id, ok: false, error: { code: "INVALID_REQUEST", message: "Result could not be passed to the app" } });
          }
        });
    } else if (m.t === "event-done") this.inflight = Math.max(0, this.inflight - 1);
    else if (m.t === "ready") {
      this.waiters.ready?.[0]();
      this.waiters.ready = undefined;
    } else if (m.t === "stopped") {
      this.worker.terminate();
    } else if (m.t === "fatal") this.reason ??= `crashed: ${m.message}`;
  }

  start(timeoutMs = 5000): Promise<void> {
    return new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => this.kill("onStart did not finish in time"), timeoutMs);
      this.waiters.ready = [() => (clearTimeout(timer), resolve()), (e) => (clearTimeout(timer), reject(e))];
      this.worker.postMessage({ t: "start" });
    });
  }

  /** Returns false if the app is not keeping up and the event was dropped (backpressure). */
  deliver(name: string, payload: unknown): boolean {
    if (this.exited || this.inflight >= MAX_INFLIGHT_EVENTS) return false;
    this.inflight++;
    this.worker.postMessage({ t: "event", name, payload });
    return true;
  }

  /** Lets onStop run, then terminates. */
  stop(timeoutMs = 2000): Promise<void> {
    if (this.exited) return Promise.resolve();
    return new Promise<void>((resolve) => {
      const timer = setTimeout(() => this.worker.terminate(), timeoutMs);
      this.waiters.stopped = () => (clearTimeout(timer), resolve());
      this.worker.postMessage({ t: "stop" });
    });
  }

  kill(reason: string | null) {
    if (this.exited) return;
    this.reason ??= reason;
    this.worker.terminate();
  }
}
