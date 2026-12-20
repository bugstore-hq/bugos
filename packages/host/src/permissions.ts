// OS-005 Permission Manager: grants, runtime checks, revocation, temporary grants and an audit trail.
import { BugOSError } from "@bugos/protocol";

export interface AuditEntry {
  ts: number;
  appId: string;
  permission: string;
  action: "granted" | "revoked" | "denied" | "expired";
}

export class PermissionManager {
  private grants = new Map<string, Map<string, number | null>>(); // appId → permission → expiry (null = until revoked)
  audit: AuditEntry[] = [];
  onChange: () => void = () => {};
  onRevoke: (appId: string, permission: string) => void = () => {};

  private record(appId: string, permission: string, action: AuditEntry["action"]) {
    this.audit.push({ ts: Date.now(), appId, permission, action });
    if (this.audit.length > 500) this.audit.shift();
  }

  grant(appId: string, permission: string, temporaryMs?: number): void {
    if (!this.grants.has(appId)) this.grants.set(appId, new Map());
    this.grants.get(appId)!.set(permission, temporaryMs ? Date.now() + temporaryMs : null);
    this.record(appId, permission, "granted");
    this.onChange();
  }

  revoke(appId: string, permission: string): void {
    if (!this.grants.get(appId)?.delete(permission)) return;
    this.record(appId, permission, "revoked");
    this.onChange();
    this.onRevoke(appId, permission);
  }

  revokeAll(appId: string): void {
    this.grants.delete(appId);
    this.onChange();
  }

  has(appId: string, permission: string): boolean {
    const g = this.grants.get(appId);
    if (!g || !g.has(permission)) return false;
    const expiry = g.get(permission)!;
    if (expiry !== null && expiry <= Date.now()) {
      g.delete(permission);
      this.record(appId, permission, "expired");
      this.onChange();
      this.onRevoke(appId, permission);
      return false;
    }
    return true;
  }

  /** SEC-005: called on every privileged operation. */
  check(appId: string, permission: string): void {
    if (this.has(appId, permission)) return;
    this.record(appId, permission, "denied");
    throw new BugOSError("PERMISSION_DENIED", `${appId} does not have the "${permission}" permission`);
  }

  list(appId: string): string[] {
    return [...(this.grants.get(appId)?.keys() ?? [])].filter((p) => this.has(appId, p));
  }

  /** Only permanent grants are persisted. */
  toJSON(): Record<string, string[]> {
    const out: Record<string, string[]> = {};
    for (const [appId, g] of this.grants) out[appId] = [...g].filter(([, exp]) => exp === null).map(([p]) => p);
    return out;
  }

  load(data: Record<string, string[]>): void {
    for (const [appId, perms] of Object.entries(data)) this.grants.set(appId, new Map(perms.map((p) => [p, null])));
  }
}
