import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { persistEnvVarTo, readEnvFileVar, resolveDeviceToken, tokenFingerprint } from "./env.js";

const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-env-"));
try {
  const f = path.join(dir, ".env");
  persistEnvVarTo(f, "DEVICE_TOKEN", "r1_revoked_new", true);
  persistEnvVarTo(f, "R1_REVOKED_DEVICE_TOKENS", tokenFingerprint("old-token"), true);
  assert.equal(readEnvFileVar(f, "DEVICE_TOKEN"), "r1_revoked_new");
  assert.equal(readEnvFileVar(f, "MISSING"), "");
  assert.equal((fs.statSync(f).mode & 0o777).toString(8), "600");
  const revoked = readEnvFileVar(f, "R1_REVOKED_DEVICE_TOKENS");

  // docker run -e DEVICE_TOKEN=old-token after a revoke: the saved token wins.
  assert.deepEqual(resolveDeviceToken("old-token", "r1_revoked_new", revoked), { token: "r1_revoked_new", overridden: true, source: "file" });
  // A new token passed in the environment is used as-is.
  assert.deepEqual(resolveDeviceToken("fresh-token", "r1_revoked_new", revoked), { token: "fresh-token", overridden: false, source: "env" });
  // Nothing revoked: the environment wins, as before.
  assert.deepEqual(resolveDeviceToken("env-token", "file-token", ""), { token: "env-token", overridden: false, source: "env" });
  // Both revoked: a fresh unusable token, never the revoked one.
  const both = resolveDeviceToken("old-token", "old-token", revoked);
  assert.equal(both.overridden, true);
  assert.equal(both.source, "locked");
  assert.notEqual(both.token, "old-token");
  assert.match(both.token, /^r1_revoked_[0-9a-f]{32}$/);
  // The fingerprint does not contain the token.
  assert.ok(!tokenFingerprint("old-token").includes("old-token"));

  console.log("ENV / REVOKE TEST PASSED");
} catch (err) {
  console.error("ENV TEST FAILED:", err);
  process.exitCode = 1;
} finally {
  fs.rmSync(dir, { recursive: true, force: true });
}
