// OS-008 Storage Manager: one private, quota-limited namespace per app.
import { existsSync, mkdirSync, readFileSync, writeFileSync, rmSync } from "node:fs";
import { join } from "node:path";
import { BugOSError } from "@bugos/protocol";

export const STORAGE_QUOTA_BYTES = 1024 * 1024;

export class StorageManager {
  private dir: string;
  private cache = new Map<string, Record<string, unknown>>();

  constructor(dir: string) {
    this.dir = dir;
    mkdirSync(dir, { recursive: true });
  }

  private file(appId: string) {
    return join(this.dir, `${appId}.json`);
  }

  private load(appId: string): Record<string, unknown> {
    if (!this.cache.has(appId)) {
      const f = this.file(appId);
      this.cache.set(appId, existsSync(f) ? JSON.parse(readFileSync(f, "utf8")) : {});
    }
    return this.cache.get(appId)!;
  }

  get(appId: string, key: string): unknown {
    return this.load(appId)[key];
  }

  set(appId: string, key: string, value: unknown): void {
    if (typeof key !== "string" || !key || key.length > 200) throw new BugOSError("INVALID_REQUEST", "Invalid storage key");
    const next = { ...this.load(appId), [key]: value };
    const text = JSON.stringify(next);
    if (text === undefined || Buffer.byteLength(text) > STORAGE_QUOTA_BYTES) throw new BugOSError("RESOURCE_LIMIT", "Storage quota exceeded");
    this.cache.set(appId, JSON.parse(text));
    writeFileSync(this.file(appId), text);
  }

  delete(appId: string, key: string): void {
    const data = this.load(appId);
    if (!(key in data)) return;
    delete data[key];
    writeFileSync(this.file(appId), JSON.stringify(data));
  }

  keys(appId: string): string[] {
    return Object.keys(this.load(appId));
  }

  bytesUsed(appId: string): number {
    return Buffer.byteLength(JSON.stringify(this.load(appId)));
  }

  /** SEC-011: export and delete. */
  export(appId: string): Record<string, unknown> {
    return structuredClone(this.load(appId));
  }

  clear(appId: string): void {
    this.cache.delete(appId);
    rmSync(this.file(appId), { force: true });
  }
}
