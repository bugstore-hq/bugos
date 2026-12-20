// Bundles an app directory (manifest.json + src/main.ts) into a signed .bug package.
import { readFileSync, existsSync, readdirSync, statSync } from "node:fs";
import { join, relative } from "node:path";
import { build } from "esbuild";
import { fileURLToPath } from "node:url";
import { packApp } from "./package.ts";
import type { SigningKey } from "./package.ts";
import { validateManifest } from "./manifest.ts";
import type { AppManifest } from "@bugos/protocol";

export const APP_GLOBAL = "__bugosApp";

function walk(dir: string, base: string, out: Record<string, Uint8Array>) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) walk(p, base, out);
    else out[relative(base, p).split("\\").join("/")] = readFileSync(p);
  }
}

export interface BuildResult {
  manifest: AppManifest;
  bytes: Buffer;
  fileName: string;
}

export async function buildApp(appDir: string, key?: SigningKey): Promise<BuildResult> {
  const manifestPath = join(appDir, "manifest.json");
  if (!existsSync(manifestPath)) throw new Error(`No manifest.json in ${appDir}`);
  const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  const problems = validateManifest(manifest);
  if (problems.length) throw new Error(`Invalid manifest.json:\n  - ${problems.join("\n  - ")}`);
  const entry = ["src/main.ts", "src/main.js", "main.ts"].map((f) => join(appDir, f)).find(existsSync);
  if (!entry) throw new Error(`No entry point: expected src/main.ts in ${appDir}`);

  const result = await build({
    entryPoints: [entry],
    bundle: true,
    write: false,
    format: "iife",
    globalName: APP_GLOBAL,
    platform: "neutral",
    mainFields: ["module", "main"],
    target: "es2022",
    logLevel: "silent",
    // The SDK is not on npm, so an app kept outside this workspace gets the tools' own copy.
    alias: { "@bugos/sdk": fileURLToPath(import.meta.resolve("@bugos/sdk")) },
  });
  const files: Record<string, Uint8Array> = {
    "manifest.json": Buffer.from(JSON.stringify(manifest, null, 2)),
    "main.js": result.outputFiles[0].contents,
  };
  for (const icon of ["icon.png", "icon.svg"]) if (existsSync(join(appDir, icon))) files[icon] = readFileSync(join(appDir, icon));
  for (const dir of ["assets", "ui"]) if (existsSync(join(appDir, dir))) walk(join(appDir, dir), appDir, files);
  return { manifest, bytes: packApp(files, key), fileName: `${manifest.id}-${manifest.version}.bug` };
}
