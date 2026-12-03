import type { R1Mode } from "../../shared/protocol.js";

export interface SessionTurn {
  role: "user" | "model";
  text: string;
  mode: R1Mode;
  timestamp: number;
}

export interface RecentVisual {
  jpeg: Buffer;
  capturedAt: number;
  caption?: string;
}

/**
 * Rolling multi-turn conversation memory + recent SEE visual context for the R1 Gateway.
 * Auto-expires after idle timeout so stale topics don't pollute fresh pocket queries.
 */
export class ConversationSession {
  private readonly maxTurns: number;
  private readonly idleTimeoutMs: number;
  private readonly imageTtlMs: number;

  private turns: SessionTurn[] = [];
  private lastActivityMs = 0;
  private lastVisual: RecentVisual | null = null;

  constructor(opts?: { maxTurns?: number; idleTimeoutMs?: number; imageTtlMs?: number }) {
    this.maxTurns = opts?.maxTurns ?? 12; // 6 full user+model exchanges
    this.idleTimeoutMs = opts?.idleTimeoutMs ?? 20 * 60_000; // 20 minutes
    this.imageTtlMs = opts?.imageTtlMs ?? 5 * 60_000; // 5 minutes
  }

  private pruneIfExpired(now = Date.now()): void {
    if (this.lastActivityMs > 0 && now - this.lastActivityMs > this.idleTimeoutMs) {
      this.turns = [];
      this.lastVisual = null;
    }
    if (this.lastVisual && now - this.lastVisual.capturedAt > this.imageTtlMs) {
      this.lastVisual = null;
    }
  }

  reset(): void {
    this.turns = [];
    this.lastVisual = null;
    this.lastActivityMs = 0;
  }

  recordExchange(mode: R1Mode, userText: string, modelText: string, jpeg?: Buffer): void {
    const now = Date.now();
    this.pruneIfExpired(now);
    const u = userText.trim();
    const m = modelText.trim();
    if (u) {
      this.turns.push({ role: "user", text: u.slice(0, 800), mode, timestamp: now });
    }
    if (m) {
      this.turns.push({ role: "model", text: m.slice(0, 1200), mode, timestamp: now });
    }
    while (this.turns.length > this.maxTurns) {
      this.turns.shift();
    }
    if (jpeg && jpeg.length > 0) {
      this.lastVisual = { jpeg, capturedAt: now, caption: m.slice(0, 240) };
    }
    this.lastActivityMs = now;
  }

  getHistory(): SessionTurn[] {
    this.pruneIfExpired();
    return [...this.turns];
  }

  getRecentVisual(): RecentVisual | null {
    this.pruneIfExpired();
    return this.lastVisual;
  }

  turnCount(): number {
    this.pruneIfExpired();
    return this.turns.length;
  }
}
