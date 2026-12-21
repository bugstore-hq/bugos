// Runs inside each app's QuickJS context before the app's own code. Builds the `ctx` object the
// SDK describes; every call crosses to the host through one permission-checked function.
(function () {
  const g = globalThis;
  const hostCall = g.__bugosHostCall;
  const sleep = g.__bugosSleep;
  const handlers = new Map();
  let def = null;

  const text = (a) => {
    if (typeof a === "string") return a;
    if (a instanceof Error) return a.stack || a.message;
    try { return JSON.stringify(a); } catch (_) { return String(a); }
  };
  const call = async (method, ...args) => {
    const r = JSON.parse(await hostCall(method, JSON.stringify(args)));
    if (r.ok) return r.value;
    const e = new Error(r.error.message);
    e.name = "BugOSError";
    e.code = r.error.code;
    throw e;
  };
  const log = (level) => (...args) => { call("log", level, args.map(text).join(" ")).catch(() => {}); };
  const fatal = (e) => e && /out of memory|stack overflow/i.test(String(e.message));

  g.console = { log: log("info"), info: log("info"), warn: log("warn"), error: log("error"), debug: log("debug") };
  let timerSeq = 0;
  const live = new Set();
  g.setTimeout = (fn, ms, ...a) => {
    const id = ++timerSeq;
    live.add(id);
    sleep(Math.max(0, Math.min(Number(ms) || 0, 60000))).then(() => { if (live.delete(id)) fn(...a); });
    return id;
  };
  g.clearTimeout = (id) => { live.delete(id); };

  const api = (method) => (...args) => call(method, ...args);
  const ctx = {
    app: null,
    log: log("info"),
    events: {
      on(event, handler) {
        if (typeof handler !== "function") throw new TypeError("handler must be a function");
        if (!handlers.has(event)) {
          handlers.set(event, []);
          call("events.subscribe", event).catch((e) => log("error")("Cannot subscribe to " + event + ": " + e.message));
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
        return async (request) => {
          if (!request || typeof request.onText !== "function") return call("ai.chat", request);
          const id = "s" + ++seq;
          let done = false;
          const answer = call("ai.chat", { prompt: request.prompt, system: request.system, model: request.model, stream: id });
          (async () => {
            let v = 0;
            while (!done) {
              const next = await call("ai.chat.next", id, v).catch(() => null);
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
      speech: { transcribe: api("ai.speech.transcribe"), synthesize: (r) => call("audio.speak", r && r.text, r) },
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

  g.__bugos = {
    async start(info) {
      ctx.app = info;
      const exported = g.__bugosApp;
      def = exported && exported.default ? exported.default : exported;
      if (!def || typeof def !== "object") throw new Error("main.js must export an app created with defineApp()");
      if (def.onStart) await def.onStart(ctx);
    },
    async event(name, payload) {
      for (const h of handlers.get(name) || []) {
        try {
          await h(payload);
        } catch (e) {
          if (fatal(e)) throw e;
          log("error")("Unhandled error in " + name + " handler: " + (e && e.code ? e.code + ": " : "") + (e && e.message ? e.message : text(e)));
        }
      }
    },
    async stop() {
      try { if (def && def.onStop) await def.onStop(ctx); } catch (e) { log("error")("onStop failed: " + e.message); }
    },
  };
})();
