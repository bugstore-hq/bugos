// The Bugstore organisation: the one body that publishes the Bugstore catalogue.
//
// Developers do not publish. They submit a signed package; the organisation reviews it and, if it
// accepts, publishes it into the catalogue under the organisation's own key. Its folder holds:
//
//   org.json                       who the organisation is, and its public key
//   developers.json                which developer key owns which app (set by the first accepted version)
//   submissions/<id>-<version>/    package.bug and submission.json (pending, accepted or rejected)
//   repo/                          the published catalogue that phones read (see repo.ts)
import { existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { readPackage } from "./package.ts";
import type { SigningKey } from "./package.ts";
import { fingerprint, updateRepo } from "./repo.ts";
import type { RepoIndex, StoreMeta } from "./repo.ts";

export const ORG_NAME = "Bugstore";

export interface Org {
  name: string;
  description: string;
  publicKey: string;
  fingerprint: string;
}
export interface Developer {
  name: string;
  /** The apps this key owns. Only this key can update them. */
  apps: string[];
  since: number;
}
export interface Submission {
  ref: string;
  id: string;
  name: string;
  version: string;
  developer: string;
  /** The key the package is signed with (base64 SPKI). */
  key: string;
  category: string;
  changes?: string;
  submitted: number;
  status: "pending" | "accepted" | "rejected";
  decided?: number;
  reason?: string;
}
/** What a reviewer needs to know before deciding. */
export interface Review {
  submission: Submission;
  /** First version of this app in the store. */
  newApp: boolean;
  /** A developer key the organisation has not accepted anything from before. */
  newDeveloper: boolean;
  published: string | null;
  permissions: string[];
  /** Permissions the published version does not have. */
  newPermissions: string[];
  size: number;
  /** Reasons this cannot be accepted as it stands. */
  blockers: string[];
}

const read = <T>(file: string, fallback: T): T => (existsSync(file) ? JSON.parse(readFileSync(file, "utf8")) : fallback);
const write = (file: string, value: unknown) => writeFileSync(file, JSON.stringify(value, null, 2) + "\n");
const newer = (a: string, b: string) => {
  const x = a.split(".").map(Number), y = b.split(".").map(Number);
  for (let i = 0; i < 3; i++) if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) > (y[i] ?? 0);
  return false;
};

/** Creates the organisation's folder, or checks that an existing one belongs to this key. */
export function initOrg(dir: string, key: SigningKey, description = "The app catalogue for Bug."): Org {
  mkdirSync(join(dir, "submissions"), { recursive: true });
  const existing = read<Org | null>(join(dir, "org.json"), null);
  if (existing && existing.publicKey !== key.publicKey) throw new Error("This folder belongs to an organisation with a different key");
  const org: Org = { name: ORG_NAME, description: existing?.description ?? description, publicKey: key.publicKey, fingerprint: fingerprint(key.publicKey) };
  write(join(dir, "org.json"), org);
  if (!existsSync(join(dir, "developers.json"))) write(join(dir, "developers.json"), {});
  if (!existsSync(join(dir, "repo", "index.json"))) updateRepo(join(dir, "repo"), [], key, { name: ORG_NAME, description: org.description });
  return org;
}

export function readOrg(dir: string): Org {
  const org = read<Org | null>(join(dir, "org.json"), null);
  if (!org) throw new Error(`There is no Bugstore organisation in ${dir}. Create it with "bugos store init".`);
  return org;
}

const developers = (dir: string) => read<Record<string, Developer>>(join(dir, "developers.json"), {});
const published = (dir: string) => read<RepoIndex | null>(join(dir, "repo", "index.json"), null);
const ownerOf = (dir: string, appId: string) => Object.entries(developers(dir)).find(([, d]) => d.apps.includes(appId))?.[0] ?? null;

/** A developer hands a signed package to the organisation. Nothing is published by this. */
export function submit(dir: string, bytes: Uint8Array, meta: StoreMeta = {}, now = Date.now()): Submission {
  readOrg(dir);
  const pkg = readPackage(bytes);
  const m = pkg.manifest;
  if (!pkg.signer) throw new Error(`${m.name} is not signed. Bugstore only takes packages signed by their developer.`);
  const ref = `${m.id}-${m.version}`;
  const folder = join(dir, "submissions", ref);
  const earlier = read<Submission | null>(join(folder, "submission.json"), null);
  if (earlier?.status === "accepted") throw new Error(`${m.name} ${m.version} is already in Bugstore. Raise the version to submit a change.`);
  const submission: Submission = {
    ref, id: m.id, name: m.name, version: m.version, developer: m.author, key: pkg.signer,
    category: meta.category ?? "Other", ...(meta.changes ? { changes: meta.changes } : {}), submitted: now, status: "pending",
  };
  mkdirSync(folder, { recursive: true });
  writeFileSync(join(folder, "package.bug"), bytes);
  write(join(folder, "submission.json"), submission);
  return submission;
}

export function submissions(dir: string, status?: Submission["status"]): Submission[] {
  const root = join(dir, "submissions");
  if (!existsSync(root)) return [];
  // A submission whose file names a different folder is ignored: it could point a review at another package.
  return readdirSync(root).map((ref) => { const s = read<Submission | null>(join(root, ref, "submission.json"), null); return s && s.ref === ref ? s : null; })
    .filter((s): s is Submission => s !== null && (!status || s.status === status)).sort((a, b) => a.submitted - b.submitted);
}

function find(dir: string, ref: string): Submission {
  const all = submissions(dir);
  // The full reference, or just the app id when only one version of it is waiting.
  const hit = all.find((s) => s.ref === ref) ?? all.filter((s) => s.id === ref && s.status === "pending").at(-1);
  if (!hit) throw new Error(`No submission called ${ref}`);
  return hit;
}

export function review(dir: string, ref: string): Review {
  const submission = find(dir, ref);
  const bytes = readFileSync(join(dir, "submissions", submission.ref, "package.bug"));
  const pkg = readPackage(bytes); // checked again: the folder could have been changed since it was submitted
  const listed = published(dir)?.apps.find((a) => a.id === submission.id) ?? null;
  const current = listed?.versions[0] ?? null;
  const owner = ownerOf(dir, submission.id);
  const blockers: string[] = [];
  const m = pkg.manifest;
  // submission.json is written by whoever submits, so every claim in it is held against the signed package.
  if (pkg.signer !== submission.key || m.id !== submission.id || m.version !== submission.version || submission.ref !== `${m.id}-${m.version}`) blockers.push("The package no longer matches what was submitted");
  else if (m.name !== submission.name || m.author !== submission.developer) blockers.push("The submission names a different app or developer than the package does");
  if (owner && owner !== submission.key) blockers.push(`${submission.name} belongs to another developer key`);
  if (current && !newer(submission.version, current.version)) blockers.push(`Version ${submission.version} is not newer than the published ${current.version}`);
  return {
    submission, newApp: !listed, newDeveloper: !(submission.key in developers(dir)), published: current?.version ?? null,
    permissions: pkg.manifest.permissions, newPermissions: pkg.manifest.permissions.filter((p) => !(current?.permissions ?? []).includes(p)),
    size: bytes.length, blockers,
  };
}

/** The organisation accepts a submission: it goes into the catalogue, signed with the organisation's key. */
export function accept(dir: string, ref: string, key: SigningKey, now = Date.now()): Submission {
  const org = readOrg(dir);
  if (org.publicKey !== key.publicKey) throw new Error("Only the organisation's own key can publish to Bugstore");
  const r = review(dir, ref);
  const s = r.submission;
  if (s.status !== "pending") throw new Error(`${s.ref} was already ${s.status}`);
  if (r.blockers.length) throw new Error(`${s.ref} cannot be accepted: ${r.blockers.join("; ")}`);
  const devs = developers(dir);
  const dev = (devs[s.key] ??= { name: s.developer, apps: [], since: now });
  if (!dev.apps.includes(s.id)) dev.apps.push(s.id);
  write(join(dir, "developers.json"), devs);
  const bytes = readFileSync(join(dir, "submissions", s.ref, "package.bug"));
  updateRepo(join(dir, "repo"), [{ bytes, meta: { category: s.category, changes: s.changes } }], key, { name: ORG_NAME, description: org.description }, now);
  const done: Submission = { ...s, status: "accepted", decided: now };
  write(join(dir, "submissions", s.ref, "submission.json"), done);
  return done;
}

export function reject(dir: string, ref: string, reason: string, now = Date.now()): Submission {
  const s = find(dir, ref);
  if (s.status !== "pending") throw new Error(`${s.ref} was already ${s.status}`);
  const done: Submission = { ...s, status: "rejected", decided: now, reason };
  write(join(dir, "submissions", s.ref, "submission.json"), done);
  return done;
}

/** What a pull request to the catalogue amounts to. */
export interface PullCheck {
  /** The submissions the pull request adds. */
  reviews: Review[];
  /** Reasons the pull request cannot be taken as it stands. */
  problems: string[];
}

const SUBMISSION_FILE = /^submissions\/([A-Za-z0-9][A-Za-z0-9._-]*)\/(package\.bug|submission\.json)$/;
const SUBMISSION_KEYS = ["ref", "id", "name", "version", "developer", "key", "category", "changes", "submitted", "status"];
const MAX_SUBMISSION_BYTES = 8 * 1024 * 1024;

function tree(root: string, at = ""): Map<string, "file" | "other"> {
  const out = new Map<string, "file" | "other">();
  for (const name of readdirSync(join(root, at))) {
    if (!at && name === ".git") continue;
    const rel = at ? `${at}/${name}` : name;
    const st = lstatSync(join(root, rel)); // never follows a link out of the folder
    if (st.isDirectory()) for (const [k, v] of tree(root, rel)) out.set(k, v);
    else out.set(rel, st.isFile() ? "file" : "other");
  }
  return out;
}

/**
 * Checks a pull request against the catalogue it wants to join. `base` is the catalogue as it stands,
 * `pull` is the same folder with the pull request applied. Developers may only add new submissions;
 * everything else in the folder belongs to the organisation. Reads both folders as data and needs no key.
 */
export function checkPull(base: string, pull: string): PullCheck {
  const problems: string[] = [];
  const before = tree(base), after = tree(pull);
  for (const [file] of before) {
    if (after.get(file) !== "file") problems.push(`Removes ${file}, which only the organisation may change`);
    else if (!readFileSync(join(base, file)).equals(readFileSync(join(pull, file)))) problems.push(`Changes ${file}, which only the organisation may change`);
  }
  const refs = new Set<string>();
  for (const [file, kind] of after) {
    if (before.has(file)) continue;
    const hit = SUBMISSION_FILE.exec(file);
    if (kind !== "file" || !hit) problems.push(`Adds ${file}. A submission is only submissions/<app id>-<version>/package.bug and submission.json`);
    else refs.add(hit[1]);
  }
  if (!refs.size && !problems.length) problems.push("This pull request does not add a submission");
  const reviews: Review[] = [];
  for (const ref of refs) {
    const folder = join(pull, "submissions", ref);
    const bad = (why: string) => problems.push(`${ref}: ${why}`);
    if (after.get(`submissions/${ref}/package.bug`) !== "file" || after.get(`submissions/${ref}/submission.json`) !== "file") { bad("needs both package.bug and submission.json"); continue; }
    if (lstatSync(join(folder, "package.bug")).size > MAX_SUBMISSION_BYTES) { bad("the package is too large"); continue; }
    let s: Submission;
    try { s = JSON.parse(readFileSync(join(folder, "submission.json"), "utf8")); } catch { bad("submission.json is not valid JSON"); continue; }
    if (typeof s !== "object" || s === null || Array.isArray(s)) { bad("submission.json is not a submission"); continue; }
    const extra = Object.keys(s).filter((k) => !SUBMISSION_KEYS.includes(k));
    if (extra.length) { bad(`submission.json has fields a developer cannot set: ${extra.join(", ")}`); continue; }
    if (s.ref !== ref) { bad("submission.json names a different folder"); continue; }
    if (s.status !== "pending") { bad("a new submission must be pending; only the organisation decides"); continue; }
    if (typeof s.category !== "string" || s.category.length > 30 || (s.changes !== undefined && (typeof s.changes !== "string" || s.changes.length > 500)) || typeof s.submitted !== "number") { bad("the category, release note or date is not usable"); continue; }
    try {
      const r = review(pull, ref);
      reviews.push(r);
      for (const b of r.blockers) bad(b);
    } catch (e) {
      bad((e as Error).message);
    }
  }
  return { reviews, problems };
}
