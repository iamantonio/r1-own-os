import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

export type GuardAction = "allow" | "confirm" | "block";

export interface GuardDecision {
  action: GuardAction;
  reason: string;
  requirePin: boolean;
}

export interface GuardLedgerRow {
  ts: string;
  command: string;
  params_summary: Record<string, unknown>;
  action: GuardAction;
  reason: string;
  approved_by?: string;
  prev_hash: string;
  hash: string;
}

const SENSITIVE_PATH_PATTERNS = [
  /muse-state/i,
  /sdk_token/i,
  /pairing\.json/i,
  /\.env(\.|$)/i,
  /\/etc\/shadow/i,
  /\.ssh(\/|$)/i,
];

const ALLOW_COMMANDS = new Set([
  "device.health",
  "device.guide",
  "r1.notify",
  "r1.buzz",
  "r1.set_timer",
  "r1.cancel_timer",
  "r1.set_volume",
  "r1.set_emotion",
  "r1.speak",
  "display.show_image",
  "vault.search",
  "vault.read",
  "vault.save",
  "vault.append",
  "vault.daily_digest",
  "vault.profile_remember",
  "agents.status",
  "agents.list",
]);

const CONFIRM_COMMANDS: Record<string, { reason: string; requirePin: boolean }> = {
  "r1.camera_capture": {
    reason: "Remote camera capture requires physical confirmation on the R1",
    requirePin: false,
  },
  "agents.dispatch": {
    reason: "Dispatching a local Mac coding/CLI agent requires owner confirmation",
    requirePin: true,
  },
};

const SECRET_RE = /(mgst_[A-Za-z0-9_-]{10,}|Bearer\s+[A-Za-z0-9._:-]+|(?:token|password|secret|api_key)\s*[:=]\s*[^\s,"']+)/gi;

function maskSecrets(value: unknown, depth = 0): unknown {
  if (depth > 4) return "[truncated]";
  if (typeof value === "string") {
    const masked = value.replace(SECRET_RE, "[REDACTED]");
    return masked.length > 160 ? `${masked.slice(0, 157)}...` : masked;
  }
  if (Array.isArray(value)) {
    return value.slice(0, 10).map((v) => maskSecrets(v, depth + 1));
  }
  if (value && typeof value === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (/token|secret|password|key|data_b64|jpeg_b64|wav_b64/i.test(k) && typeof v === "string") {
        out[k] = {
          bytes: v.length,
          sha256: crypto.createHash("sha256").update(v).digest("hex").slice(0, 16),
        };
      } else {
        out[k] = maskSecrets(v, depth + 1);
      }
    }
    return out;
  }
  return value;
}

function containsSensitivePath(value: unknown, depth = 0): string | null {
  if (depth > 4) return null;
  if (typeof value === "string") {
    for (const pat of SENSITIVE_PATH_PATTERNS) {
      if (pat.test(value)) return pat.source;
    }
    return null;
  }
  if (Array.isArray(value)) {
    for (const item of value) {
      const hit = containsSensitivePath(item, depth + 1);
      if (hit) return hit;
    }
    return null;
  }
  if (value && typeof value === "object") {
    for (const v of Object.values(value as Record<string, unknown>)) {
      const hit = containsSensitivePath(v, depth + 1);
      if (hit) return hit;
    }
  }
  return null;
}

/**
 * Policy + tamper-evident SHA-256 hash-chained JSONL audit ledger for Muse -> R1 commands
 * (modeled on Meta's muse-gadget-sdk examples/command_guard). Fails closed on ledger error.
 */
export class MuseCommandGuard {
  private readonly ledgerPath: string;
  private lastHash = "0".repeat(64);

  constructor(ledgerPath: string) {
    this.ledgerPath = ledgerPath;
    fs.mkdirSync(path.dirname(ledgerPath), { recursive: true });
    this.lastHash = this.readTailHash();
  }

  private readTailHash(): string {
    try {
      if (!fs.existsSync(this.ledgerPath)) return "0".repeat(64);
      const raw = fs.readFileSync(this.ledgerPath, "utf8").trim();
      if (!raw) return "0".repeat(64);
      const lines = raw.split(/\r?\n/);
      const last = JSON.parse(lines[lines.length - 1]) as Partial<GuardLedgerRow>;
      return typeof last.hash === "string" && last.hash.length === 64 ? last.hash : "0".repeat(64);
    } catch {
      return "0".repeat(64);
    }
  }

  evaluate(command: string, params: Record<string, unknown>): GuardDecision {
    const sensitiveHit = containsSensitivePath(params);
    if (sensitiveHit) {
      return {
        action: "block",
        reason: `Blocked access to sensitive path pattern (${sensitiveHit})`,
        requirePin: false,
      };
    }

    if (command === "r1.camera_gaze") {
      const angle = typeof params.angle === "number" ? params.angle : Number(params.angle);
      const preset = typeof params.preset === "string" ? params.preset.trim().toLowerCase() : "";
      if (angle === 90 || preset === "park") {
        return { action: "allow", reason: "Parking camera for privacy is always allowed", requirePin: false };
      }
      return {
        action: "confirm",
        reason: "Adjusting camera gaze requires physical confirmation on the R1",
        requirePin: false,
      };
    }

    if (command === "r1.location") {
      // The gateway lowers "precise" to "city" unless LOCATION_SHARING=precise.
      if (params.precision === "precise") {
        return {
          action: "confirm",
          reason: "Sharing your exact location requires physical confirmation on the R1",
          requirePin: false,
        };
      }
      return { action: "allow", reason: "City-level location is allowed by R1 policy", requirePin: false };
    }

    if (command in CONFIRM_COMMANDS) {
      const rule = CONFIRM_COMMANDS[command];
      return { action: "confirm", reason: rule.reason, requirePin: rule.requirePin };
    }

    if (ALLOW_COMMANDS.has(command)) {
      return { action: "allow", reason: "Allowed by R1 policy", requirePin: false };
    }

    // Drop-in or unknown commands default to confirm (fail-safe)
    return {
      action: "confirm",
      reason: `Unlisted command '${command}' requires owner confirmation`,
      requirePin: true,
    };
  }

  record(
    command: string,
    params: Record<string, unknown>,
    decision: GuardDecision,
    approvedBy?: string
  ): boolean {
    try {
      const base = {
        ts: new Date().toISOString(),
        command,
        params_summary: maskSecrets(params) as Record<string, unknown>,
        action: decision.action,
        reason: decision.reason,
        ...(approvedBy ? { approved_by: approvedBy } : {}),
        prev_hash: this.lastHash,
      };
      const canonical = JSON.stringify(base);
      const hash = crypto.createHash("sha256").update(this.lastHash + canonical).digest("hex");
      const row: GuardLedgerRow = { ...base, hash };
      fs.appendFileSync(this.ledgerPath, JSON.stringify(row) + "\n", { mode: 0o600 });
      this.lastHash = hash;
      return true;
    } catch {
      return false;
    }
  }

  static verifyLedger(ledgerPath: string): { ok: boolean; count: number; error?: string } {
    if (!fs.existsSync(ledgerPath)) return { ok: true, count: 0 };
    const raw = fs.readFileSync(ledgerPath, "utf8").trim();
    if (!raw) return { ok: true, count: 0 };
    const lines = raw.split(/\r?\n/);
    let expectedPrev = "0".repeat(64);
    for (let i = 0; i < lines.length; i++) {
      let row: GuardLedgerRow;
      try {
        row = JSON.parse(lines[i]) as GuardLedgerRow;
      } catch {
        return { ok: false, count: i, error: `line ${i + 1}: invalid JSON` };
      }
      if (row.prev_hash !== expectedPrev) {
        return { ok: false, count: i, error: `line ${i + 1}: prev_hash mismatch` };
      }
      const { hash, ...base } = row;
      const computed = crypto
        .createHash("sha256")
        .update(expectedPrev + JSON.stringify(base))
        .digest("hex");
      if (computed !== hash) {
        return { ok: false, count: i, error: `line ${i + 1}: hash mismatch (row modified)` };
      }
      expectedPrev = hash;
    }
    return { ok: true, count: lines.length };
  }
}
