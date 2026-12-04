import crypto from "node:crypto";
import fs from "node:fs";

/** Minimal .env loader (no dependencies). Values already in the environment win. */
export function loadEnvFile(envPath: string): void {
  if (!fs.existsSync(envPath)) return;
  const lines = fs.readFileSync(envPath, "utf8").split(/\r?\n/);
  for (const raw of lines) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    const eq = line.indexOf("=");
    if (eq <= 0) continue;
    const key = line.slice(0, eq).trim();
    const val = line.slice(eq + 1).trim().replace(/^["']|["']$/g, "");
    if (!(key in process.env) || process.env[key] === "") {
      process.env[key] = val;
    }
  }
}

/** Write KEY=value into an env file (mode 0600), replacing an existing line. */
export function persistEnvVarTo(envPath: string, key: string, value: string, createIfMissing = false): void {
  if (!fs.existsSync(envPath)) {
    if (!createIfMissing) return;
    fs.writeFileSync(envPath, "", { mode: 0o600 });
  }
  const cur = fs.readFileSync(envPath, "utf8");
  const re = new RegExp(`^${key}=.*`, "m");
  const next = re.test(cur) ? cur.replace(re, `${key}=${value}`) : `${cur.trimEnd()}\n${key}=${value}\n`;
  fs.writeFileSync(envPath, next, { mode: 0o600 });
}

/** One KEY's value as written in an env file, or "" if absent. */
export function readEnvFileVar(envPath: string, key: string): string {
  if (!fs.existsSync(envPath)) return "";
  const m = fs.readFileSync(envPath, "utf8").match(new RegExp(`^${key}=(.*)$`, "m"));
  return m ? m[1].trim().replace(/^["']|["']$/g, "") : "";
}

/** Short, non-reversible fingerprint of a token, for the revoked list. */
export function tokenFingerprint(token: string): string {
  return crypto.createHash("sha256").update(token, "utf8").digest("hex").slice(0, 32);
}

/**
 * The device token to use at startup. A revoke saves the fingerprints of the
 * tokens it replaced (R1_REVOKED_DEVICE_TOKENS) next to the new token. If the
 * environment still passes a revoked token (docker run -e DEVICE_TOKEN=<old>
 * after a restart), the token saved in the file wins, so a restart cannot
 * bring a revoked token back. A new token passed in the environment still works.
 */
export function resolveDeviceToken(
  fromEnv: string,
  fromFile: string,
  revokedList: string
): { token: string; overridden: boolean; source: "env" | "file" | "locked" } {
  const revoked = new Set(revokedList.split(",").map((s) => s.trim()).filter(Boolean));
  if (!fromEnv || !revoked.has(tokenFingerprint(fromEnv))) return { token: fromEnv, overridden: false, source: "env" };
  if (fromFile && !revoked.has(tokenFingerprint(fromFile))) return { token: fromFile, overridden: true, source: "file" };
  // Nothing usable: lock the device out until a new DEVICE_TOKEN is set.
  return { token: `r1_revoked_${crypto.randomBytes(16).toString("hex")}`, overridden: true, source: "locked" };
}
