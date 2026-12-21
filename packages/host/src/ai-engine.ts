// AI Engine, Model Manager and the inference half of the Scheduler (OS-006).
// One shared queue for every app: models are reused, requests are prioritised, timed out and cancellable.
import { createHash } from "node:crypto";
import { BugOSError } from "@bugos/protocol";
import type { AICapability } from "@bugos/protocol";

export interface ModelManifest {
  id: string;
  name: string;
  version: string;
  capabilities: AICapability[];
  backend: string;
  /** True when inference never leaves this machine. */
  offline: boolean;
  license: string;
  minimumRamMB?: number;
  quantization?: string;
  /** Backend-specific settings, e.g. endpoint and model name. */
  options?: Record<string, string>;
}

export interface Media {
  bytes: Buffer;
  mime: string;
}

export interface Backend {
  id: string;
  run(model: ModelManifest, capability: AICapability, input: any, signal: AbortSignal): Promise<any>;
}

interface Job {
  /** A particular model the caller asked for. */
  model?: string;
  capability: AICapability;
  input: unknown;
  owner: string;
  priority: number;
  timeoutMs: number;
  seq: number;
  resolve: (v: any) => void;
  reject: (e: Error) => void;
}

export class AIEngine {
  models: ModelManifest[] = [];
  backends = new Map<string, Backend>();
  /** When true, only models that run locally may be used. Never falls back silently. */
  offlineMode = true;
  private queue: Job[] = [];
  private running: { job: Job; controller: AbortController } | null = null;
  private seq = 0;
  onInference: (info: { owner: string; capability: string; model: string; ms: number; ok: boolean }) => void = () => {};

  registerBackend(b: Backend) {
    this.backends.set(b.id, b);
  }

  /** Later registrations with `prefer` take priority for the capabilities they provide. */
  registerModel(m: ModelManifest, prefer = false) {
    this.models = this.models.filter((x) => x.id !== m.id);
    if (prefer) this.models.unshift(m);
    else this.models.push(m);
  }

  removeModel(id: string) {
    this.models = this.models.filter((m) => m.id !== id);
  }

  /** Every usable model for a capability, preferred first. */
  modelsFor(capability: AICapability): ModelManifest[] {
    return this.models.filter((m) => m.capabilities.includes(capability) && this.backends.has(m.backend));
  }

  modelFor(capability: AICapability, id?: string): ModelManifest | undefined {
    const usable = this.modelsFor(capability);
    return id === undefined ? usable[0] : usable.find((m) => m.id === id);
  }

  supports(capability: AICapability): boolean {
    return !!this.modelFor(capability);
  }

  request<T = any>(capability: AICapability, input: unknown, opts: { owner: string; priority?: number; timeoutMs?: number; model?: string }): Promise<T> {
    return new Promise<T>((resolve, reject) => {
      if (this.queue.length >= 32) return reject(new BugOSError("RESOURCE_LIMIT", "Inference queue is full"));
      this.queue.push({ model: opts.model, capability, input, owner: opts.owner, priority: opts.priority ?? 0, timeoutMs: opts.timeoutMs ?? 60000, seq: this.seq++, resolve, reject });
      this.pump();
    });
  }

  /** Cancel everything an app has queued or running. */
  cancelOwner(owner: string) {
    for (const j of this.queue.filter((j) => j.owner === owner)) j.reject(new BugOSError("CANCELLED", "Inference cancelled"));
    this.queue = this.queue.filter((j) => j.owner !== owner);
    if (this.running?.job.owner === owner) this.running.controller.abort(new BugOSError("CANCELLED", "Inference cancelled"));
  }

  cancelAll() {
    for (const owner of new Set([...this.queue.map((j) => j.owner), ...(this.running ? [this.running.job.owner] : [])])) this.cancelOwner(owner);
  }

  private pump() {
    if (this.running || !this.queue.length) return;
    this.queue.sort((a, b) => b.priority - a.priority || a.seq - b.seq);
    const job = this.queue.shift()!;
    const controller = new AbortController();
    this.running = { job, controller };
    const started = Date.now();
    let model = "none";
    this.execute(job, controller, (m) => (model = m))
      .then(
        (v) => {
          this.onInference({ owner: job.owner, capability: job.capability, model, ms: Date.now() - started, ok: true });
          job.resolve(v);
        },
        (e) => {
          this.onInference({ owner: job.owner, capability: job.capability, model, ms: Date.now() - started, ok: false });
          job.reject(e);
        },
      )
      .finally(() => {
        this.running = null;
        this.pump();
      });
  }

  private async execute(job: Job, controller: AbortController, used: (id: string) => void): Promise<unknown> {
    const model = this.modelFor(job.capability, job.model);
    if (!model) throw new BugOSError("MODEL_NOT_INSTALLED", job.model ? `The model ${job.model} is not installed, or cannot do ${job.capability}` : `No installed model provides ${job.capability}`);
    if (this.offlineMode && !model.offline)
      throw new BugOSError("OFFLINE_REQUIRED", `${model.name} is a remote model and BugOS is in offline mode`);
    used(model.id);
    const backend = this.backends.get(model.backend)!;
    const timer = setTimeout(() => controller.abort(new BugOSError("TIMEOUT", `${job.capability} timed out`)), job.timeoutMs);
    const aborted = new Promise<never>((_, reject) => {
      controller.signal.addEventListener("abort", () => reject(controller.signal.reason), { once: true });
    });
    try {
      return await Promise.race([backend.run(model, job.capability, job.input, controller.signal), aborted]);
    } catch (e) {
      if (e instanceof BugOSError) throw e;
      throw new BugOSError("INFERENCE_FAILED", (e as Error)?.message ?? String(e));
    } finally {
      clearTimeout(timer);
    }
  }
}

// ---------------------------------------------------------------------------------------------
// Backend: any OpenAI-compatible server (llama.cpp server, Ollama, LM Studio …).
// Local-first: a loopback endpoint counts as offline; anything else is a remote provider.

export function isLoopback(endpoint: string): boolean {
  try {
    const h = new URL(endpoint).hostname;
    return h === "localhost" || h === "127.0.0.1" || h === "[::1]" || h === "::1";
  } catch {
    return false;
  }
}

export function openAICompatibleModel(endpoint: string, model: string, capabilities?: AICapability[]): ModelManifest {
  return {
    id: `openai-compatible:${model}`,
    name: model,
    version: "external",
    capabilities: capabilities ?? ["text.chat", "text.translate", "vision.analyze", "vision.ocr"],
    backend: "openai-compatible",
    offline: isLoopback(endpoint),
    license: "MODEL_SPECIFIC_LICENSE",
    options: { endpoint: endpoint.replace(/\/+$/, ""), model },
  };
}

export class OpenAICompatibleBackend implements Backend {
  id = "openai-compatible";

  async run(model: ModelManifest, capability: AICapability, input: any, signal: AbortSignal): Promise<any> {
    const image = (m: Media) => ({ type: "image_url", image_url: { url: `data:${m.mime};base64,${m.bytes.toString("base64")}` } });
    let messages: unknown[];
    switch (capability) {
      case "text.chat":
        messages = [...(input.system ? [{ role: "system", content: input.system }] : []), { role: "user", content: input.prompt }];
        break;
      case "text.translate":
        messages = [
          { role: "system", content: `Translate the user's text${input.from ? ` from ${input.from}` : ""} to ${input.to}. Reply with the translation only.` },
          { role: "user", content: input.text },
        ];
        break;
      case "vision.analyze":
        messages = [{ role: "user", content: [{ type: "text", text: input.prompt }, image(input.image)] }];
        break;
      case "vision.ocr":
        messages = [{ role: "user", content: [{ type: "text", text: "Transcribe all text visible in this image exactly. Reply with the text only, or an empty reply if there is none." }, image(input.image)] }];
        break;
      default:
        throw new BugOSError("MODEL_NOT_INSTALLED", `${model.name} does not provide ${capability}`);
    }
    const res = await fetch(`${model.options!.endpoint}/chat/completions`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ model: model.options!.model, messages, stream: false }),
      signal,
    });
    if (!res.ok) throw new BugOSError("INFERENCE_FAILED", `Model server returned ${res.status}`);
    const data = (await res.json()) as any;
    const text = String(data?.choices?.[0]?.message?.content ?? "").trim();
    if (capability === "text.translate") return { text, from: input.from ?? "auto", to: input.to };
    return { text };
  }
}

// ---------------------------------------------------------------------------------------------
// Backend: deterministic mock, for the simulator and tests. It recognises fixture scenes by hash.

export interface MockScene {
  sha256: string;
  description: string;
  text?: string;
  identify?: { name: string; confidence: number; facts: string };
}

/** Simulated microphones produce clips with this header followed by the transcript. */
export const SIM_AUDIO_MARKER = "BUGOS-SIM-AUDIO\n";

const PHRASES: Record<string, string>[] = [
  { en: "emergency exit", es: "salida de emergencia", fr: "sortie de secours", de: "notausgang", hi: "आपातकालीन निकास" },
  { en: "where is the train station?", es: "¿dónde está la estación de tren?", fr: "où est la gare ?", de: "wo ist der bahnhof?", hi: "रेलवे स्टेशन कहाँ है?" },
  { en: "thank you", es: "gracias", fr: "merci", de: "danke", hi: "धन्यवाद" },
  { en: "how much does this cost?", es: "¿cuánto cuesta esto?", fr: "combien ça coûte ?", de: "wie viel kostet das?", hi: "इसकी कीमत क्या है?" },
  { en: "good morning", es: "buenos días", fr: "bonjour", de: "guten morgen", hi: "सुप्रभात" },
];

export const MOCK_MODEL: ModelManifest = {
  id: "bugos-mock",
  name: "BugOS Mock Models",
  version: "1.0",
  capabilities: ["text.chat", "text.translate", "text.embed", "vision.analyze", "vision.ocr", "speech.transcribe"],
  backend: "mock",
  offline: true,
  license: "Apache-2.0",
  minimumRamMB: 0,
};

export class MockBackend implements Backend {
  id = "mock";
  private scenes: Map<string, MockScene>;
  delayMs: number;

  constructor(scenes: MockScene[] = [], delayMs = 0) {
    this.scenes = new Map(scenes.map((s) => [s.sha256, s]));
    this.delayMs = delayMs;
  }

  async run(_model: ModelManifest, capability: AICapability, input: any, signal: AbortSignal): Promise<any> {
    if (this.delayMs) await new Promise((r) => setTimeout(r, this.delayMs));
    signal.throwIfAborted();
    const scene = (m: Media) => this.scenes.get(createHash("sha256").update(m.bytes).digest("hex"));
    switch (capability) {
      case "text.chat":
      {
        const text = `(mock model) No local language model is installed, so this is a canned reply to: "${String(input.prompt).slice(0, 120)}"`;
        if (typeof input.onText === "function") for (let i = 12; i < text.length; i += 12) { input.onText(text.slice(0, i)); await new Promise((r) => setTimeout(r, 70)); }
        return { text };
      }
      case "text.translate": {
        const key = String(input.text).trim().toLowerCase();
        for (const row of PHRASES) {
          const from = Object.keys(row).find((l) => row[l] === key);
          if (from && row[input.to]) return { text: row[input.to], from, to: input.to };
        }
        return { text: `[${input.to}] ${input.text}`, from: input.from ?? "und", to: input.to };
      }
      case "text.embed": {
        const h = createHash("sha256").update(String(input.text)).digest();
        return { vector: [...h].map((b) => b / 127.5 - 1) };
      }
      case "vision.analyze": {
        const s = scene(input.image);
        if (!s) return { text: `(mock model) I received a ${Math.round(input.image.bytes.length / 1024)} KB image, but no local vision model is installed to describe it.` };
        if (s.identify && /species|landmark|identif|what (kind|is this)/i.test(input.prompt))
          return { text: `${s.identify.name}. ${s.identify.facts}`, confidence: s.identify.confidence };
        return { text: s.description, confidence: 0.9 };
      }
      case "vision.ocr":
        return { text: scene(input.image)?.text ?? "" };
      case "speech.transcribe": {
        const raw = (input.audio as Media).bytes.toString("utf8");
        return { text: raw.startsWith(SIM_AUDIO_MARKER) ? raw.slice(SIM_AUDIO_MARKER.length) : "", language: input.language && input.language !== "auto" ? input.language : "en" };
      }
    }
  }
}
