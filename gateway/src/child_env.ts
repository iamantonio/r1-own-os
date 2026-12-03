/**
 * Environment for child processes (Muse workers, MCP servers).
 *
 * Children used to inherit all of process.env, which holds the device, bridge
 * and admin tokens, the approval PIN and every provider API key; an MCP server
 * fetched with `npx -y` could read them all. Now a child gets the basics a
 * runtime needs, anything with an allowed prefix, and what the caller passes
 * explicitly.
 */
const BASE_KEYS = [
  "PATH",
  "HOME",
  "USER",
  "LOGNAME",
  "SHELL",
  "LANG",
  "LC_ALL",
  "LC_CTYPE",
  "TERM",
  "TZ",
  "TMPDIR",
  "SSL_CERT_FILE",
  "SSL_CERT_DIR",
  "NODE_EXTRA_CA_CERTS",
  "VIRTUAL_ENV",
  "PYTHONPATH",
  "PYTHONUNBUFFERED",
];

export function childEnv(
  allowPrefixes: string[] = [],
  extra: Record<string, string | undefined> = {}
): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = {};
  for (const key of BASE_KEYS) {
    if (process.env[key] !== undefined) env[key] = process.env[key];
  }
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined && allowPrefixes.some((p) => key.startsWith(p))) env[key] = value;
  }
  for (const [key, value] of Object.entries(extra)) {
    if (value !== undefined) env[key] = value;
  }
  return env;
}
