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
