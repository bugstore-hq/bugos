import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { packApp } from "@bugos/app-bundler";
import type { SigningKey } from "@bugos/app-bundler";
import { BugOSHost, MockBackend, MOCK_MODEL } from "@bugos/host";
import type { HostOptions } from "@bugos/host";
import { SimDevice, loadScenes } from "@bugos/simulator";

export const scenes = loadScenes();
export const tmp = () => mkdtempSync(join(tmpdir(), "bugos-test-"));
export const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export async function until(check: () => boolean, what = "condition", ms = 3000) {
  const start = Date.now();
  while (!check()) {
    if (Date.now() - start > ms) throw new Error(`Timed out waiting for ${what}`);
    await sleep(10);
  }
}

export function manifest(over: Record<string, unknown> = {}) {
  return {
    id: "com.test.app",
    name: "Test",
    description: "Test app",
    version: "1.0.0",
    sdkVersion: "0.1.0",
    entry: "main.js",
    author: "Tests",
    permissions: ["camera.capture", "ai.vision", "audio.speak", "storage.private"],
    events: ["button.pressed"],
    requirements: { capabilities: [], ai: [] },
    resources: { memoryMB: 32, backgroundExecution: false, networkAccess: false },
    ...over,
  };
}

/** Packs plain JavaScript as an app. `body` is the inside of onStart(ctx). */
export function pack(body: string, over: Record<string, unknown> = {}, key?: SigningKey, extra: Record<string, Uint8Array> = {}) {
  const main = `var __bugosApp = { default: { async onStart(ctx) { ${body} } } };`;
  return packApp({ "manifest.json": Buffer.from(JSON.stringify(manifest(over))), "main.js": Buffer.from(main), ...extra }, key);
}

export async function rig(opts: Partial<HostOptions> = {}) {
  const host = new BugOSHost({ dataDir: tmp(), developerMode: true, watchdogMs: 600, ...opts });
  host.ai.registerBackend(new MockBackend(scenes));
  host.ai.registerModel(MOCK_MODEL);
  const beetle = new SimDevice("beetle", scenes, { latencyMs: 0 });
  const phone = new SimDevice("phone", scenes, { latencyMs: 0 });
  phone.setScene("sign");
  await host.pairDevice(phone.connect());
  await host.pairDevice(beetle.connect());
  const logs: string[] = [];
  host.on("log", (l) => logs.push(`${l.source}: ${l.message}`));
  /** Install, grant everything and start. */
  const run = async (bytes: Buffer) => {
    const m = await host.installApp(bytes);
    host.grant(m.id, "all");
    host.setActiveApp(m.id);
    await host.startApp(m.id);
    return m.id;
  };
  return { host, beetle, phone, logs, run };
}
