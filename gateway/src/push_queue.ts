import fs from "node:fs";
import { WebSocket } from "ws";
import type { EdisonEmotion } from "../../shared/protocol.js";

export interface ProactivePush {
  id: string;
  source: string;
  title: string;
  body: string;
  emotion: EdisonEmotion;
  speak?: boolean;
  /** What to read aloud when it differs from the body (e.g. a short approval summary). */
  spokenText?: string;
  prop?: "none" | "umbrella" | "laptop" | "notetaker";
  job_id?: string;
}

export interface QueuedProactivePush extends ProactivePush {
  queued_at: number;
}

export const PENDING_PUSH_TTL_MS = 24 * 60 * 60_000;
export const PENDING_PUSH_MAX = 20;

export interface PushQueueDeps {
  /** File the pending queue is persisted to (survives a gateway restart). */
  file: string;
  /** The current device socket, if any. */
  device(): WebSocket | null;
  /** True if this socket announced caps:["push_ack"] and confirms each push. */
  confirms(ws: WebSocket): boolean;
  /** Writes one proactive_push message to the device. */
  send(item: QueuedProactivePush): void;
}

/** A title for a push that came without one: a leading heading, else "<source> Update". */
export function inferProactiveTitle(source: string, body: string): string {
  const firstLine = body.split(/\r?\n/, 1)[0]?.trim() || "";
  const headingMatch = firstLine.match(/^(?:#{1,3}\s+|\*\*)([^*#\n]{3,48})(?:\*\*)?$/);
  if (headingMatch?.[1]) {
    return headingMatch[1].trim().slice(0, 60);
  }
  if (/\b(morning|daily|evening|weekly)?\s*briefing\b/i.test(body.slice(0, 200))) {
    return `${source} Briefing`.slice(0, 60);
  }
  return `${source} Update`.slice(0, 60);
}

/**
 * Proactive pushes for the R1. While the device is away, pushes wait in a
 * persisted queue (24 h, newest 20) and go out when it reconnects.
 *
 * Builds that announce caps:["push_ack"] confirm every push. For those, a push
 * stays queued until confirmed, marked as in flight to the socket it was
 * written to. A half-open socket accepts writes silently, so when that socket
 * closes (or a newer socket replaces it before the old one times out), the
 * push simply goes out again. Older builds get fire-and-forget delivery.
 */
export class PushQueue {
  private pending: QueuedProactivePush[];
  private readonly inFlight = new Map<string, WebSocket>();

  constructor(private readonly deps: PushQueueDeps) {
    this.pending = this.load();
  }

  get size(): number {
    return this.pending.length;
  }

  /** Sends now if the device is connected, else queues. Returns true if sent. */
  deliverOrQueue(item: ProactivePush): boolean {
    const ws = this.deps.device();
    if (ws && ws.readyState === WebSocket.OPEN) {
      this.sendTo(ws, { ...item, queued_at: Date.now() });
      return true;
    }
    // R1 is asleep or offline: persist so it appears as soon as the device wakes up.
    const cutoff = Date.now() - PENDING_PUSH_TTL_MS;
    this.pending = this.pending.filter((p) => p.queued_at >= cutoff && p.id !== item.id);
    this.pending.push({ ...item, queued_at: Date.now() });
    if (this.pending.length > PENDING_PUSH_MAX) this.pending = this.pending.slice(-PENDING_PUSH_MAX);
    this.save();
    console.log(`[gateway] queued proactive_push id=${item.id} (${item.title}) for R1 wake-up (${this.pending.length} pending)`);
    return false;
  }

  /** The device confirmed a push (push_ack). */
  confirm(id: string): void {
    this.inFlight.delete(id);
    const before = this.pending.length;
    this.pending = this.pending.filter((p) => p.id !== id);
    if (this.pending.length !== before) this.save();
  }

  /** A device socket closed: its in-flight pushes are due again, now on the current socket if any. */
  release(ws: WebSocket): void {
    for (const [id, s] of this.inFlight) if (s === ws) this.inFlight.delete(id);
    const current = this.deps.device();
    if (current && current !== ws && current.readyState === WebSocket.OPEN) this.flush(current);
  }

  /** Sends every queued push not already in flight to this (current) socket. */
  flush(ws: WebSocket): void {
    if (!this.pending.length) return;
    if (this.deps.device() !== ws || ws.readyState !== WebSocket.OPEN) return;
    const cutoff = Date.now() - PENDING_PUSH_TTL_MS;
    const live = this.pending.filter((p) => p.queued_at >= cutoff);
    const acks = this.deps.confirms(ws);
    const keep: QueuedProactivePush[] = [];
    let sent = 0;
    for (const item of live) {
      if (this.inFlight.get(item.id) === ws || this.deps.device() !== ws || ws.readyState !== WebSocket.OPEN) {
        keep.push(item); // already sent to this socket, or the socket went away mid-flush
        continue;
      }
      this.sendTo(ws, item);
      sent++;
      if (acks) keep.push(item); // stays until push_ack
    }
    this.pending = keep;
    if (sent) console.log(`[gateway] flushed ${sent} queued proactive_push message(s) to R1`);
    this.save();
  }

  private sendTo(ws: WebSocket, item: QueuedProactivePush): void {
    this.deps.send(item);
    if (!this.deps.confirms(ws)) return;
    if (!this.pending.some((p) => p.id === item.id)) {
      this.pending = [...this.pending, item].slice(-PENDING_PUSH_MAX);
      this.save();
    }
    this.inFlight.set(item.id, ws);
  }

  private load(): QueuedProactivePush[] {
    try {
      if (!fs.existsSync(this.deps.file)) return [];
      const parsed = JSON.parse(fs.readFileSync(this.deps.file, "utf8"));
      if (!Array.isArray(parsed)) return [];
      const cutoff = Date.now() - PENDING_PUSH_TTL_MS;
      return parsed.filter(
        (item): item is QueuedProactivePush =>
          Boolean(item && typeof item.id === "string" && typeof item.body === "string" && Number(item.queued_at) >= cutoff)
      );
    } catch {
      return [];
    }
  }

  private save(): void {
    try {
      // Write-then-rename, so a crash mid-write can't leave a truncated queue.
      const tmp = `${this.deps.file}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify(this.pending, null, 2), { mode: 0o600 });
      fs.renameSync(tmp, this.deps.file);
    } catch (err) {
      console.error("[gateway] failed to persist pending pushes:", (err as Error).message);
    }
  }
}
