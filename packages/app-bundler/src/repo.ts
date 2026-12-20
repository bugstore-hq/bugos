// A Bugstore repository: a folder any static web server can host.
//
//   index.json         the catalogue: every app, and for each its published versions, newest first
//   index.sig.json     an Ed25519 signature over index.json, made with the repository's key
//   packages/*.bug     the packages themselves, each signed by its developer
//
// A phone pins the repository key the first time it adds the repository, checks the signature on
// every refresh, and checks each download against the size, SHA-256 and developer key in the index.
import { createHash, createPrivateKey, createPublicKey, sign, verify } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { readPackage } from "./package.ts";
import type { SigningKey } from "./package.ts";

export const REPO_FORMAT = 1;
/** How many versions of an app a repository keeps. */
export const KEEP_VERSIONS = 3;

export interface RepoVersion {
  version: string;
  sdkVersion: string;
  file: string;
  size: number;
  sha256: string;
  permissions: string[];
  requirements: { capabilities: string[]; ai: string[] };
  added: number;
  /** What changed in this version, in a sentence or two. */
  changes?: string;
}
export interface RepoApp {
  id: string;
  name: string;
  summary: string;
  author: string;
  icon?: { symbol: string; color?: string };
  category: string;
  /** The developer key every version of this app is signed with (base64 SPKI). */
  signer: string;
  versions: RepoVersion[];
}
export interface RepoIndex {
  format: number;
  name: string;
  description: string;
  /** When the index was written. A phone refuses an index older than the one it has. */
  updated: number;
  apps: RepoApp[];
}
export interface IndexSignature {
  algorithm: "ed25519";
  publicKey: string;
  digest: string;
  signature: string;
}
/** Catalogue details that are not in an app's manifest. */
export interface StoreMeta {
  category?: string;
  changes?: string;
}

const sha256 = (b: Uint8Array) => createHash("sha256").update(b).digest("hex");

/** A repository key's fingerprint: what a person compares before trusting a repository. */
export function fingerprint(publicKey: string): string {
  return sha256(Buffer.from(publicKey, "base64"));
}

function compareVersions(a: string, b: string): number {
  const x = a.split(".").map(Number), y = b.split(".").map(Number);
  for (let i = 0; i < Math.max(x.length, y.length); i++) if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) - (y[i] ?? 0);
  return 0;
}

export function signIndex(index: Uint8Array, key: SigningKey): IndexSignature {
  const digest = sha256(index);
  const priv = createPrivateKey({ key: Buffer.from(key.privateKey, "base64"), type: "pkcs8", format: "der" });
  return { algorithm: "ed25519", publicKey: key.publicKey, digest, signature: sign(null, Buffer.from(digest), priv).toString("base64") };
}

/** Returns the signing key if the signature matches the index, otherwise throws. */
export function verifyIndex(index: Uint8Array, sig: IndexSignature): string {
  const pub = createPublicKey({ key: Buffer.from(sig.publicKey, "base64"), type: "spki", format: "der" });
  if (sig.algorithm !== "ed25519" || sig.digest !== sha256(index) || !verify(null, Buffer.from(sig.digest), pub, Buffer.from(sig.signature, "base64")))
    throw new Error("The repository index does not match its signature");
  return sig.publicKey;
}

export interface RepoInput {
  bytes: Uint8Array;
  meta?: StoreMeta;
}

/**
 * Adds packages to the repository in `dir` (creating it if needed) and rewrites the signed index.
 * Versions already published stay; the oldest drop off once an app has more than KEEP_VERSIONS.
 */
export function updateRepo(dir: string, packages: RepoInput[], key: SigningKey, info: { name?: string; description?: string } = {}, now = Date.now()): RepoIndex {
  mkdirSync(join(dir, "packages"), { recursive: true });
  const indexPath = join(dir, "index.json");
  const previous: RepoIndex | null = existsSync(indexPath) ? JSON.parse(readFileSync(indexPath, "utf8")) : null;
  const apps = new Map<string, RepoApp>((previous?.apps ?? []).map((a) => [a.id, a]));

  for (const { bytes, meta } of packages) {
    const pkg = readPackage(bytes);
    const m = pkg.manifest;
    if (!pkg.signer) throw new Error(`${m.name} is not signed. A repository only carries signed packages.`);
    const existing = apps.get(m.id);
    if (existing && existing.signer !== pkg.signer) throw new Error(`${m.name} is already in this repository under a different developer key`);
    const file = `packages/${m.id}-${m.version}.bug`;
    const version: RepoVersion = {
      version: m.version, sdkVersion: m.sdkVersion, file, size: bytes.length, sha256: sha256(bytes),
      permissions: m.permissions, requirements: { capabilities: m.requirements.capabilities, ai: m.requirements.ai },
      added: existing?.versions.find((v) => v.version === m.version)?.added ?? now,
      ...(meta?.changes ? { changes: meta.changes } : {}),
    };
    writeFileSync(join(dir, file), bytes);
    const versions = [version, ...(existing?.versions ?? []).filter((v) => v.version !== m.version)].sort((a, b) => compareVersions(b.version, a.version));
    const newest = versions[0].version === m.version;
    apps.set(m.id, {
      // The listing describes the newest version.
      id: m.id,
      name: newest ? m.name : existing!.name,
      summary: newest ? m.description : existing!.summary,
      author: newest ? m.author : existing!.author,
      ...(newest ? (m.icon ? { icon: m.icon } : {}) : existing!.icon ? { icon: existing!.icon } : {}),
      category: meta?.category ?? existing?.category ?? "Other",
      signer: pkg.signer,
      versions: versions.slice(0, KEEP_VERSIONS),
    });
  }

  const index: RepoIndex = {
    format: REPO_FORMAT,
    name: info.name ?? previous?.name ?? "Bugstore repository",
    description: info.description ?? previous?.description ?? "",
    updated: Math.max(now, (previous?.updated ?? 0) + 1),
    apps: [...apps.values()].sort((a, b) => a.name.localeCompare(b.name)),
  };
  const body = Buffer.from(JSON.stringify(index, null, 2) + "\n");
  writeFileSync(indexPath, body);
  writeFileSync(join(dir, "index.sig.json"), JSON.stringify(signIndex(body, key), null, 2) + "\n");
  return index;
}
