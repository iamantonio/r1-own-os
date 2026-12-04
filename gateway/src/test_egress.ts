import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { EgressLedger } from "./egress.js";

const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-egress-"));
try {
  const file = path.join(dir, "egress-today.json");
  let day = "2026-12-03";
  const a = new EgressLedger(file, () => day);
  for (let i = 0; i < 50; i++) a.record("Google (TTS)", { textChars: 10 });
  a.record("Web pages", { host: "example.com" });
  assert.equal(a.today().providers["Google (TTS)"].requests, 50);
  assert.ok(!fs.existsSync(file), "writes are batched, not one per record");
  a.flush();
  assert.ok(!fs.existsSync(`${file}.tmp`), "temp file renamed into place");
  const b = new EgressLedger(file, () => day);
  assert.equal(b.today().providers["Google (TTS)"].text_chars, 500, "counts reload after a restart");
  assert.deepEqual(b.today().providers["Web pages"].hosts, ["example.com"]);
  day = "2026-12-04";
  assert.deepEqual(b.today().providers, {}, "a new day starts empty");
  console.log("EGRESS LEDGER TEST PASSED");
} catch (err) {
  console.error("EGRESS TEST FAILED:", err);
  process.exitCode = 1;
} finally {
  fs.rmSync(dir, { recursive: true, force: true });
}
