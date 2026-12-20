import { existsSync, mkdirSync, readFileSync, writeFileSync, statSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { generateSigningKey } from "@bugos/app-bundler";
import type { SigningKey } from "@bugos/app-bundler";
import { buildApp } from "@bugos/app-bundler/build";

export const DEFAULT_PORT = 4780;

/** A per-project developer key, created on first use. It identifies you; it is not a store key. */
export function devKey(root: string): SigningKey {
  // Reuse a key from a parent folder (a monorepo root) before creating a new one.
  for (let dir = resolve(root); ; dir = dirname(dir)) {
    const found = join(dir, ".bugos", "dev-key.json");
    if (existsSync(found)) return JSON.parse(readFileSync(found, "utf8"));
    if (dirname(dir) === dir) break;
  }
  const file = join(root, ".bugos", "dev-key.json");
  const key = generateSigningKey();
  mkdirSync(join(root, ".bugos"), { recursive: true });
  writeFileSync(file, JSON.stringify(key, null, 2), { mode: 0o600 });
  return key;
}

/** Where the Bugstore organisation lives: --store <dir>, or the nearest bug-store/registry folder. */
export function storeDir(root: string, flags: Record<string, string | true>): string {
  if (typeof flags.store === "string") return resolve(flags.store);
  for (let dir = resolve(root); ; dir = dirname(dir)) {
    if (existsSync(join(dir, "bug-store", "registry"))) return join(dir, "bug-store", "registry");
    if (dirname(dir) === dir) break;
  }
  return join(resolve(root), "bug-store", "registry");
}

/** The Bugstore organisation's key: it signs the catalogue. Separate from the developer key that signs apps. */
export function repoKey(root: string): SigningKey {
  for (let dir = resolve(root); ; dir = dirname(dir)) {
    const found = join(dir, ".bugos", "repo-key.json");
    if (existsSync(found)) return JSON.parse(readFileSync(found, "utf8"));
    if (dirname(dir) === dir) break;
  }
  const key = generateSigningKey();
  mkdirSync(join(root, ".bugos"), { recursive: true });
  writeFileSync(join(root, ".bugos", "repo-key.json"), JSON.stringify(key, null, 2), { mode: 0o600 });
  return key;
}

/** Accepts an app directory (built on the fly) or a ready .bug file. */
export async function loadPackage(path: string, root: string): Promise<Buffer> {
  const p = resolve(path);
  if (!existsSync(p)) throw new Error(`Not found: ${path}`);
  if (statSync(p).isFile()) return readFileSync(p);
  return (await buildApp(p, devKey(root))).bytes;
}

export function parseArgs(argv: string[]) {
  const flags: Record<string, string | true> = {};
  const positional: string[] = [];
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a.startsWith("--")) {
      const next = argv[i + 1];
      if (next !== undefined && !next.startsWith("--")) flags[a.slice(2)] = argv[++i];
      else flags[a.slice(2)] = true;
    } else positional.push(a);
  }
  return { flags, positional };
}

export function hostUrl(flags: Record<string, string | true>): string {
  return typeof flags.host === "string" ? flags.host.replace(/\/+$/, "") : `http://localhost:${flags.port ?? DEFAULT_PORT}`;
}

export async function api(base: string, path: string, init?: RequestInit): Promise<any> {
  let res: Response;
  try {
    res = await fetch(base + path, init);
  } catch {
    throw new Error(`No BugOS host is running at ${base}. Start one with "bugos simulate" or "bugos dev".`);
  }
  const body = (await res.json()) as any;
  if (!res.ok) throw new Error(body?.error ? `${body.error.code}: ${body.error.message}` : `Request failed (${res.status})`);
  return body;
}
