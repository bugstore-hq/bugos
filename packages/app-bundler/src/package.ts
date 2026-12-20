// The .bug package: a zip of manifest.json, main.js, optional icon/assets/ui, and signature.json.
import { createHash, generateKeyPairSync, createPrivateKey, createPublicKey, sign, verify } from "node:crypto";
import { BugOSError } from "@bugos/protocol";
import type { AppManifest } from "@bugos/protocol";
import { zip, unzip } from "./zip.ts";
import { validateManifest } from "./manifest.ts";

export const LIMITS = { maxEntries: 200, maxTotalBytes: 8 * 1024 * 1024, maxEntryBytes: 2 * 1024 * 1024 };
const ALLOWED = /^(manifest\.json|main\.js|icon\.(png|svg)|signature\.json|(assets|ui)\/[A-Za-z0-9._\-/]+)$/;

export interface SigningKey {
  publicKey: string; // base64 SPKI DER
  privateKey: string; // base64 PKCS8 DER
}
export interface Signature {
  algorithm: "ed25519";
  publicKey: string;
  digest: string;
  signature: string;
}
export type Trust = "trusted" | "untrusted" | "unsigned";
export interface BugPackage {
  manifest: AppManifest;
  files: Record<string, Buffer>;
  /** Present only when the signature verified against the package contents. */
  signer: string | null;
}

export function generateSigningKey(): SigningKey {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  return {
    publicKey: publicKey.export({ type: "spki", format: "der" }).toString("base64"),
    privateKey: privateKey.export({ type: "pkcs8", format: "der" }).toString("base64"),
  };
}

/** Digest over every file except the signature itself. */
export function digestFiles(files: Record<string, Uint8Array>): string {
  const h = createHash("sha256");
  for (const name of Object.keys(files).sort()) {
    if (name === "signature.json") continue;
    h.update(name).update("\0").update(createHash("sha256").update(files[name]).digest()).update("\n");
  }
  return h.digest("hex");
}

export function packApp(files: Record<string, Uint8Array>, key?: SigningKey): Buffer {
  const all: Record<string, Uint8Array> = { ...files };
  delete all["signature.json"];
  if (key) {
    const digest = digestFiles(all);
    const priv = createPrivateKey({ key: Buffer.from(key.privateKey, "base64"), type: "pkcs8", format: "der" });
    const sig: Signature = {
      algorithm: "ed25519",
      publicKey: key.publicKey,
      digest,
      signature: sign(null, Buffer.from(digest), priv).toString("base64"),
    };
    all["signature.json"] = Buffer.from(JSON.stringify(sig, null, 2));
  }
  return zip(all);
}

function invalid(msg: string): BugOSError {
  return new BugOSError("INVALID_PACKAGE", msg);
}

/** Validates paths, sizes, manifest and signature. Throws INVALID_PACKAGE on any problem. */
export function readPackage(bytes: Uint8Array): BugPackage {
  let files: Record<string, Buffer>;
  try {
    files = unzip(bytes, LIMITS);
  } catch (e) {
    throw invalid(`cannot read archive: ${(e as Error).message}`);
  }
  for (const [name, data] of Object.entries(files)) {
    if (name.split("/").includes("..") || name.includes("\\") || name.startsWith("/") || !ALLOWED.test(name))
      throw invalid(`path not allowed in package: ${JSON.stringify(name)}`);
    if (data.length > LIMITS.maxEntryBytes) throw invalid(`${name} is larger than ${LIMITS.maxEntryBytes} bytes`);
  }
  if (!files["manifest.json"]) throw invalid("manifest.json is missing");
  if (!files["main.js"]) throw invalid("main.js is missing");
  let manifest: unknown;
  try {
    manifest = JSON.parse(files["manifest.json"].toString("utf8"));
  } catch {
    throw invalid("manifest.json is not valid JSON");
  }
  const problems = validateManifest(manifest);
  if (problems.length) throw invalid(`invalid manifest: ${problems.join("; ")}`);

  let signer: string | null = null;
  if (files["signature.json"]) {
    try {
      const sig = JSON.parse(files["signature.json"].toString("utf8")) as Signature;
      const pub = createPublicKey({ key: Buffer.from(sig.publicKey, "base64"), type: "spki", format: "der" });
      const digest = digestFiles(files);
      if (sig.algorithm !== "ed25519" || sig.digest !== digest || !verify(null, Buffer.from(digest), pub, Buffer.from(sig.signature, "base64")))
        throw new Error("mismatch");
      signer = sig.publicKey;
    } catch {
      throw invalid("signature does not match package contents");
    }
  }
  return { manifest: manifest as AppManifest, files, signer };
}
