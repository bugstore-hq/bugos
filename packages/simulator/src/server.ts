// The simulator: a BugOS host with a simulated Beetle and a simulated phone, served to a local web UI.
// The same HTTP API is what `bugos deploy`, `bugos logs` and `bugos devices` talk to.
import { createServer } from "node:http";
import type { IncomingMessage, ServerResponse } from "node:http";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { BugOSError } from "@bugos/protocol";
import { BugOSHost, MockBackend, OpenAICompatibleBackend, openAICompatibleModel, MOCK_MODEL } from "@bugos/host";
import { SimDevice, loadScenes } from "./peer.ts";

export interface SimulatorOptions {
  dataDir: string;
  port?: number;
  /** Use a local OpenAI-compatible model server (Ollama, llama.cpp) instead of mock inference. */
  llm?: { endpoint: string; model: string };
  /** Speak app output aloud with the macOS `say` command. */
  speakAloud?: boolean;
  latencyMs?: number;
  /** Public keys whose packages show as trusted, e.g. your own developer key. */
  trustedKeys?: string[];
  /** A SearXNG server for apps that search the web. */
  searchUrl?: string;
}

export interface Simulator {
  host: BugOSHost;
  beetle: SimDevice;
  phone: SimDevice;
  url: string;
  port: number;
  close(): Promise<void>;
}

const UI_DIR = join(import.meta.dirname, "..", "ui");
const MAX_BODY = 12 * 1024 * 1024;

function readBody(req: IncomingMessage): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    req.on("data", (c: Buffer) => {
      size += c.length;
      if (size > MAX_BODY) {
        reject(new BugOSError("RESOURCE_LIMIT", "Request body too large"));
        req.destroy();
      } else chunks.push(c);
    });
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

export async function startSimulator(opts: SimulatorOptions): Promise<Simulator> {
  const scenes = loadScenes();
  const host = new BugOSHost({ dataDir: opts.dataDir, developerMode: true, trustedKeys: opts.trustedKeys, searchUrl: opts.searchUrl });
  host.ai.registerBackend(new MockBackend(scenes, opts.latencyMs === 0 ? 0 : 500));
  host.ai.registerBackend(new OpenAICompatibleBackend());
  host.ai.registerModel(MOCK_MODEL);
  if (opts.llm) host.ai.registerModel(openAICompatibleModel(opts.llm.endpoint, opts.llm.model), true);

  const beetle = new SimDevice("beetle", scenes, { latencyMs: opts.latencyMs });
  const phone = new SimDevice("phone", scenes, { latencyMs: opts.latencyMs });
  phone.setScene(scenes[1]?.id ?? scenes[0].id);
  const sims = new Map([beetle, phone].map((d) => [d.info.deviceId, d]));
  await host.pairDevice(phone.connect());
  await host.pairDevice(beetle.connect());

  // ----- live updates (server-sent events) ------------------------------------------------
  const clients = new Set<ServerResponse>();
  const broadcast = (data: unknown) => {
    const line = `data: ${JSON.stringify(data)}\n\n`;
    for (const c of clients) c.write(line);
  };
  let pending: NodeJS.Timeout | null = null;
  const stateChanged = () => {
    pending ??= setTimeout(() => {
      pending = null;
      broadcast({ type: "state" });
    }, 25);
  };
  host.on("change", stateChanged);
  host.on("log", (entry) => broadcast({ type: "log", entry }));
  host.on("speak", (s) => {
    broadcast({ type: "speak", ...s });
    if (opts.speakAloud && process.platform === "darwin") spawn("say", [s.text], { stdio: "ignore" }).on("error", () => {});
  });
  host.on("notification", (n) => broadcast({ type: "notification", ...n }));
  for (const d of sims.values()) d.on("change", stateChanged);

  // ----- optional real camera: the browser's webcam stands in for the phone camera ---------
  const frames = new Map<string, (b: Buffer) => void>();
  const webcamCapture = () =>
    new Promise<{ bytes: Buffer; mime: string }>((resolve, reject) => {
      const id = randomUUID();
      const timer = setTimeout(() => {
        frames.delete(id);
        reject(new Error("the browser did not return a camera frame"));
      }, 5000);
      frames.set(id, (bytes) => {
        clearTimeout(timer);
        frames.delete(id);
        resolve({ bytes, mime: "image/jpeg" });
      });
      broadcast({ type: "webcam-request", id });
    });

  const state = () => ({
    host: host.snapshot(),
    sim: {
      devices: [...sims.values()].map((d) => d.snapshot()),
      scenes: scenes.map((s) => ({ id: s.id, title: s.title })),
      utterance: phone.utterance,
      inference: opts.llm ? `${opts.llm.model} at ${opts.llm.endpoint}` : "mock",
    },
  });

  async function action(a: Record<string, any>) {
    const sim = () => {
      const d = sims.get(a.device);
      if (!d) throw new BugOSError("INVALID_REQUEST", `Unknown simulated device ${a.device}`);
      return d;
    };
    switch (a.action) {
      case "press":
        return sim().press(a.kind);
      case "battery":
        return sim().setBattery(Number(a.level));
      case "scene":
        return sim().setScene(String(a.scene));
      case "connection":
        if (a.connected && !sim().connected) await host.pairDevice(sim().connect());
        else if (!a.connected) sim().disconnect();
        return;
      case "utterance":
        for (const d of sims.values()) d.utterance = String(a.text ?? "").slice(0, 500);
        return stateChanged();
      case "webcam":
        phone.captureOverride = a.enabled ? webcamCapture : null;
        return stateChanged();
      case "app.start":
        host.setActiveApp(a.appId);
        return host.startApp(a.appId);
      case "app.stop":
        return host.stopApp(a.appId);
      case "app.activate":
        return host.setActiveApp(a.appId);
      case "app.uninstall":
        return host.uninstallApp(a.appId);
      case "grant":
        return host.grant(a.appId, a.permissions ?? "all");
      case "revoke":
        return host.revoke(a.appId, a.permission);
      case "ui.action":
        return host.uiAction(a.appId, a.actionId, a.value, Array.isArray(a.attachments) ? a.attachments.slice(0, 8).map((x: any) => ({ name: String(x.name), mime: String(x.mime ?? ""), bytes: Buffer.from(String(x.base64 ?? ""), "base64") })) : []);
      case "setting":
        return host.setSetting(a.appId, a.key, a.value);
      case "emergency-stop":
        return host.emergencyStop();
      case "offline":
        host.ai.offlineMode = !!a.enabled;
        return stateChanged();
      default:
        throw new BugOSError("INVALID_REQUEST", `Unknown action ${a.action}`);
    }
  }

  const json = (res: ServerResponse, status: number, body: unknown) => {
    res.writeHead(status, { "content-type": "application/json", "cache-control": "no-store" });
    res.end(JSON.stringify(body));
  };

  const server = createServer(async (req, res) => {
    try {
      const url = new URL(req.url ?? "/", "http://localhost");
      // Local tool only: refuse other sites' pages and rebinding attempts.
      const hostName = (req.headers.host ?? "").replace(/:\d+$/, "");
      const origin = req.headers.origin;
      if (!["localhost", "127.0.0.1"].includes(hostName) || (origin && !/^http:\/\/(localhost|127\.0\.0\.1):\d+$/.test(origin)))
        return json(res, 403, { ok: false, error: { code: "PERMISSION_DENIED", message: "Forbidden" } });

      if (req.method === "GET" && url.pathname === "/") {
        res.writeHead(200, { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" });
        return res.end(readFileSync(join(UI_DIR, "index.html")));
      }
      if (req.method === "GET" && url.pathname.startsWith("/scenes/")) {
        const s = scenes.find((x) => x.id === url.pathname.slice(8));
        if (!s) return json(res, 404, { ok: false });
        res.writeHead(200, { "content-type": s.mime, "content-security-policy": "default-src 'none'; style-src 'unsafe-inline'" });
        return res.end(s.bytes);
      }
      if (req.method === "GET" && url.pathname === "/api/state") return json(res, 200, state());
      if (req.method === "GET" && url.pathname === "/api/stream") {
        res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-store", connection: "keep-alive" });
        if (url.searchParams.has("backlog")) for (const entry of host.logs.slice(-100)) res.write(`data: ${JSON.stringify({ type: "log", entry })}\n\n`);
        res.write(`data: ${JSON.stringify({ type: "state" })}\n\n`);
        clients.add(res);
        req.on("close", () => clients.delete(res));
        return;
      }
      if (req.method === "POST" && url.pathname === "/api/action") {
        await action(JSON.parse((await readBody(req)).toString("utf8")));
        return json(res, 200, { ok: true });
      }
      if (req.method === "POST" && url.pathname === "/api/install") {
        const manifest = await host.installApp(await readBody(req));
        if (url.searchParams.get("grant") === "all") host.grant(manifest.id, "all");
        if (url.searchParams.has("start")) {
          host.setActiveApp(manifest.id);
          await host.startApp(manifest.id);
        }
        return json(res, 200, { ok: true, manifest });
      }
      if (req.method === "POST" && url.pathname.startsWith("/api/webcam/")) {
        frames.get(url.pathname.slice(12))?.(await readBody(req));
        return json(res, 200, { ok: true });
      }
      json(res, 404, { ok: false, error: { code: "INVALID_REQUEST", message: "Not found" } });
    } catch (e) {
      const err = e as Error & { code?: string };
      json(res, 400, { ok: false, error: { code: err.code ?? "INVALID_REQUEST", message: err.message } });
    }
  });

  const port = await new Promise<number>((resolve, reject) => {
    server.once("error", reject);
    server.listen(opts.port ?? 4780, "127.0.0.1", () => resolve((server.address() as { port: number }).port));
  });

  return {
    host,
    beetle,
    phone,
    port,
    url: `http://localhost:${port}`,
    async close() {
      for (const c of clients) c.end();
      server.closeAllConnections();
      await new Promise((r) => server.close(r));
      await host.shutdown();
    },
  };
}
