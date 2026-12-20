// OS-003 Event Bus: async dispatch with a filter hook and per-app subscription limits.
import { BugOSError } from "@bugos/protocol";

export type Deliver = (event: string, payload: unknown) => void;
export const MAX_SUBSCRIPTIONS_PER_APP = 32;

export class EventBus {
  private subs = new Map<string, Map<string, Deliver>>(); // event → appId → deliver
  /** Return false to stop an event reaching an app (permission filtering). */
  filter: (appId: string, event: string) => boolean = () => true;

  subscribe(appId: string, event: string, deliver: Deliver): void {
    let count = 0;
    for (const m of this.subs.values()) if (m.has(appId)) count++;
    if (count >= MAX_SUBSCRIPTIONS_PER_APP) throw new BugOSError("RESOURCE_LIMIT", "Too many event subscriptions");
    if (!this.subs.has(event)) this.subs.set(event, new Map());
    this.subs.get(event)!.set(appId, deliver);
  }

  unsubscribeAll(appId: string): void {
    for (const m of this.subs.values()) m.delete(appId);
  }

  /** Publishes to every subscriber, or only to `only` when given. Returns how many apps received it. */
  publish(event: string, payload: unknown, only?: string): number {
    let n = 0;
    for (const [appId, deliver] of this.subs.get(event) ?? []) {
      if (only && appId !== only) continue;
      if (!this.filter(appId, event)) continue;
      n++;
      queueMicrotask(() => deliver(event, payload));
    }
    return n;
  }
}
