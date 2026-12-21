// Runs one app inside a worker thread, in a bare V8 context with no Node APIs and no network.
// NOTE: this is the reference host's development sandbox. node:vm is not a security boundary;
// untrusted apps need the process-level isolation the PRD specifies for the Android host.
import { parentPort, workerData } from "node:worker_threads";
import vm from "node:vm";

const port = parentPort!;
const send = (msg: unknown) => port.postMessage(msg);

// Evaluated inside the app's context, so everything it creates belongs to that context.
function bootstrap(send: any, timers: any, info: any, appGlobal: string) {
  const g: any = globalThis;
  const pending = new Map();
  const handlers = new Map();
  let seq = 0;

  const call = (method: string, ...args: any[]) =>
    new Promise((resolve, reject) => {
      const id = ++seq;
      pending.set(id, { resolve, reject });
      try {
        send({ t: "call", id, method, args });
      } catch (e: any) {
        pending.delete(id);
        reject(new Error(`Could not send ${method}: ${e.message}`));
      }
    });
  const text = (a: any) => {
    if (typeof a === "string") return a;
    if (a instanceof Error) return a.stack || a.message;
    try {
      return JSON.stringify(a);
    } catch {
      return String(a);
    }
  };
  const log = (level: string) => (...args: any[]) => void call("log", level, args.map(text).join(" ")).catch(() => {});

  g.console = { log: log("info"), info: log("info"), warn: log("warn"), error: log("error"), debug: log("debug") };
  g.setTimeout = (fn: any, ms: number, ...a: any[]) => timers.setTimeout(() => fn(...a), ms);
  g.clearTimeout = (id: any) => timers.clearTimeout(id);
  g.setInterval = (fn: any, ms: number, ...a: any[]) => timers.setInterval(() => fn(...a), ms);
  g.clearInterval = (id: any) => timers.clearInterval(id);

  const api = (method: string) => (...args: any[]) => call(method, ...args);
  const ctx = {
    app: info,
    log: log("info"),
    events: {
      on(event: string, handler: any) {
        if (typeof handler !== "function") throw new TypeError("handler must be a function");
        if (!handlers.has(event)) {
          handlers.set(event, []);
          call("events.subscribe", event).catch((e: any) => log("error")(`Cannot subscribe to ${event}: ${e.message}`));
        }
        handlers.get(event).push(handler);
      },
    },
    device: { list: api("device.list") },
    camera: { capture: api("camera.capture") },
    microphone: { record: api("microphone.record") },
    ai: {
      chat: (() => {
        // Streaming: the callback cannot cross to the host, so while the answer is being written
        // this side keeps asking the host for the text so far.
        let seq = 0;
        return async (request: any) => {
          if (!request || typeof request.onText !== "function") return call("ai.chat", request);
          const id = "s" + ++seq;
          let done = false;
          const answer = call("ai.chat", { prompt: request.prompt, system: request.system, model: request.model, stream: id });
          (async () => {
            let v = 0;
            while (!done) {
              const next: any = await call("ai.chat.next", id, v).catch(() => null);
              if (done || !next) break;
              if (next.v !== v && typeof next.text === "string") { v = next.v; try { request.onText(next.text); } catch (_) {} }
            }
          })();
          try { return await answer; } finally { done = true; }
        };
      })(),
      models: api("ai.models"),
      translate: api("ai.translate"),
      embed: api("ai.embed"),
      vision: { analyze: api("ai.vision.analyze"), ocr: api("ai.vision.ocr") },
      speech: { transcribe: api("ai.speech.transcribe"), synthesize: (r: any) => call("audio.speak", r && r.text, r) },
    },
    audio: { speak: api("audio.speak") },
    haptics: { vibrate: api("haptics.vibrate") },
    storage: { get: api("storage.get"), set: api("storage.set"), delete: api("storage.delete"), keys: api("storage.keys") },
    notifications: { show: api("notifications.show") },
    ui: { render: api("ui.render"), show: api("ui.show") },
    settings: { get: api("settings.get"), all: api("settings.all"), set: api("settings.set") },
    code: { run: api("code.run") },
    web: { search: api("web.search") },
    network: { fetch: api("network.fetch") },
  };

  let def: any;
  return async function dispatch(msg: any) {
    if (msg.t === "reply") {
      const p = pending.get(msg.id);
      if (!p) return;
      pending.delete(msg.id);
      if (msg.ok) p.resolve(msg.value);
      else {
        const e: any = new Error(msg.error.message);
        e.name = "BugOSError";
        e.code = msg.error.code;
        p.reject(e);
      }
    } else if (msg.t === "event") {
      for (const h of handlers.get(msg.name) || []) {
        try {
          await h(msg.payload);
        } catch (e: any) {
          log("error")(`Unhandled error in ${msg.name} handler: ${e && e.code ? e.code + ": " : ""}${e && e.message ? e.message : text(e)}`);
        }
      }
      send({ t: "event-done" });
    } else if (msg.t === "start") {
      const exported = g[appGlobal];
      def = exported && exported.default ? exported.default : exported;
      if (!def || typeof def !== "object") throw new Error("main.js must export an app created with defineApp()");
      if (def.onStart) await def.onStart(ctx);
      send({ t: "ready" });
    } else if (msg.t === "stop") {
      try {
        if (def && def.onStop) await def.onStop(ctx);
      } catch (e: any) {
        log("error")(`onStop failed: ${e.message}`);
      }
      send({ t: "stopped" });
    }
  };
}

const context = vm.createContext(Object.create(null), { name: workerData.info.id, codeGeneration: { strings: false, wasm: false } });
let dispatch: (msg: any) => Promise<void>;
try {
  const boot = vm.runInContext(`(${bootstrap.toString()})`, context, { filename: "bugos-bootstrap.js" });
  dispatch = boot(send, { setTimeout, clearTimeout, setInterval, clearInterval }, workerData.info, workerData.appGlobal);
  vm.runInContext(workerData.code, context, { filename: "main.js", timeout: 2000 });
} catch (e) {
  send({ t: "fatal", message: (e as Error).message });
  process.exit(1);
}

process.on("unhandledRejection", (e: any) => send({ t: "call", id: 0, method: "log", args: ["error", `Unhandled rejection: ${e?.message ?? e}`] }));

port.on("message", (msg: any) => {
  if (msg.t === "ping") return send({ t: "pong" });
  dispatch(msg).catch((e) => {
    send({ t: "fatal", message: e?.message ?? String(e) });
    process.exit(1);
  });
});
