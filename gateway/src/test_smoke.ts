import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import WebSocket from "ws";
import { MuseCommandGuard } from "./tools/muse_guard.js";

const ROOT = path.resolve(import.meta.dirname, "../..");
const TMP_VAULT = path.join(ROOT, ".tmp-smoke-vault");
fs.rmSync(TMP_VAULT, { recursive: true, force: true });
// Keep the run away from the real gateway/.env (engine/persona switches write
// to it), the real Muse pairing state and the published OTA folder.
const TMP_STATE = path.join(ROOT, ".tmp-smoke-state");
fs.rmSync(TMP_STATE, { recursive: true, force: true });
fs.mkdirSync(TMP_STATE, { recursive: true });
const TMP_ENV_FILE = path.join(TMP_STATE, "gateway.env");
fs.writeFileSync(TMP_ENV_FILE, "");

const PORT = 18787;
const ENV = {
  ...process.env,
  PORT: String(PORT),
  HOST: "127.0.0.1",
  GEMINI_API_KEY: "",
  VAULT_DIR: TMP_VAULT,
  R1_ENV_FILE: TMP_ENV_FILE,
  MUSE_STATE_DIR: path.join(TMP_STATE, "muse"),
  OTA_DIR: path.join(TMP_STATE, "ota"),
  OTA_WATCH_MS: "250",
  DEVICE_TOKEN: "tok-dev",
  BRIDGE_TOKEN: "tok-bridge",
  ADMIN_TOKEN: "tok-admin",
  APPROVAL_PIN: "4321",
  BRIDGE_HOOK_PORT: "0",
  GATEWAY_WS_URL: `ws://127.0.0.1:${PORT}/ws/bridge`,
  // Never let the test bridge pick up the real mac-bridge/workspaces.json: its
  // workers can launch real (even unrestricted) agents on test prompts.
  R1_WORKSPACES_FILE: path.join(TMP_STATE, "no-workspaces.json"),
};

async function waitForHealth(requireBridge = false): Promise<void> {
  for (let i = 0; i < 60; i++) {
    try {
      const r = await fetch(`http://127.0.0.1:${PORT}/health`, { headers: { Authorization: "Bearer tok-admin" } });
      if (r.ok) {
        if (!requireBridge) return;
        const j = (await r.json()) as { mac_bridge_online?: boolean };
        if (j.mac_bridge_online) return;
      }
    } catch {}
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error(requireBridge ? "mac-bridge failed to connect" : "gateway failed to start");
}

async function run(): Promise<void> {
  const gw = spawn("npx", ["tsx", "src/server.ts"], {
    cwd: path.join(ROOT, "gateway"),
    env: ENV,
    stdio: ["ignore", "pipe", "pipe"],
  });
  const br = spawn("npx", ["tsx", "src/bridge.ts"], {
    cwd: path.join(ROOT, "mac-bridge"),
    env: ENV,
    stdio: ["ignore", "pipe", "pipe"],
  });

  try {
    await waitForHealth(true);

    const messages: Array<Record<string, unknown>> = [];
    const ws = new WebSocket(`ws://127.0.0.1:${PORT}/ws/device`, {
      headers: { Authorization: "Bearer tok-dev" },
    });

    await new Promise<void>((resolve, reject) => {
      ws.on("open", () => resolve());
      ws.on("error", reject);
    });
    ws.on("message", (d) => messages.push(JSON.parse(d.toString("utf8"))));

    const waitMsg = async (pred: (m: Record<string, unknown>) => boolean, label: string) => {
      for (let i = 0; i < 60; i++) {
        const hit = messages.find(pred);
        if (hit) return hit;
        await new Promise((r) => setTimeout(r, 100));
      }
      throw new Error(`timeout waiting for ${label}`);
    };

    const welcome = await waitMsg((m) => m.type === "welcome", "welcome");
    assert.equal(welcome.mac_bridge_online, true, "bridge should be online");

    // 1. Ask turn with audio
    const fakePcm = Buffer.alloc(3200, 0x11);
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t1", mode: "ask", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "audio_chunk", turn_id: "t1", seq: 0, pcm_b64: fakePcm.toString("base64") }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t1" }));
    await waitMsg((m) => m.type === "card" && m.mode === "ask", "ask card");
    await waitMsg((m) => m.type === "tts_chunk" && m.turn_id === "t1" && m.final === true, "ask tts final");
    const t1SentenceIdx = messages.findIndex((m) => m.type === "tts_sentence" && m.turn_id === "t1");
    const t1ChunkIdx = messages.findIndex((m) => m.type === "tts_chunk" && m.turn_id === "t1");
    assert.ok(t1SentenceIdx >= 0, "normal turn must emit tts_sentence");
    assert.ok(t1ChunkIdx > t1SentenceIdx, "tts_sentence must be emitted before tts_chunk audio");

    // 2. Memo turn -> Markdown + FTS5
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t2", mode: "memo", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t2", text_override: "Buy oat milk and inspect step motor torque" }));
    const memoCard = await waitMsg((m) => m.type === "card" && m.mode === "memo", "memo card");
    assert.ok((memoCard.meta as Record<string, string>)?.vault_note?.startsWith("memos/"));

    // Verify FTS search finds the memo
    const searchRes = await fetch(`http://127.0.0.1:${PORT}/api/vault/search?q=torque`, {
      headers: { Authorization: "Bearer tok-dev" },
    });
    const searchJson = (await searchRes.json()) as { notes: Array<{ title: string }> };
    assert.ok(searchJson.notes.length >= 1, "FTS5 search should return saved memo");

    // 3. Agent turn -> held at the gateway launch gate (PIN) -> then the bridge's
    //    risky-action check ("deploy") -> PIN rejection, then approval -> completes
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t3", mode: "agents", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t3", text_override: "deploy staging build" }));
    const findPending = (m: Record<string, unknown>, kind: string) =>
      m.type === "agent_update" && Array.isArray(m.jobs)
        ? (m.jobs as Array<Record<string, unknown>>).find(
            (j) => j.status === "awaiting_approval" && (j.approval as { kind?: string } | null)?.kind === kind
          )
        : undefined;
    const launchUpdate = await waitMsg((m) => Boolean(findPending(m, "launch")), "launch approval");
    const launchJob = findPending(launchUpdate, "launch")!;
    const launchApr = launchJob.approval as { approval_id: string; detail: string };
    assert.equal(launchApr.detail, launchJob.prompt, "launch approval must show the full prompt");

    // Not dispatched before approval; a wrong PIN keeps it held
    ws.send(
      JSON.stringify({
        type: "agent_approve",
        job_id: launchJob.job_id,
        approval_id: launchApr.approval_id,
        approved: true,
        pin: "9999",
      })
    );
    const badLaunchPin = await waitMsg((m) => m.type === "approval_result" && m.ok === false, "bad launch pin");
    assert.equal(badLaunchPin.error, "invalid_pin");
    ws.send(
      JSON.stringify({
        type: "agent_approve",
        job_id: launchJob.job_id,
        approval_id: launchApr.approval_id,
        approved: true,
        pin: "4321",
      })
    );
    await waitMsg((m) => m.type === "approval_result" && m.ok === true, "launch approval accepted");

    const approvalUpdate = await waitMsg((m) => Boolean(findPending(m, "tool")), "bridge risky-action approval");
    const job = findPending(approvalUpdate, "tool")!;
    const apr = job.approval as { approval_id: string };

    // Wrong PIN must fail
    ws.send(
      JSON.stringify({
        type: "agent_approve",
        job_id: job.job_id,
        approval_id: apr.approval_id,
        approved: true,
        pin: "0000",
      })
    );
    const badPin = await waitMsg((m) => m.type === "approval_result" && m.ok === false, "bad pin rejection");
    assert.equal(badPin.error, "invalid_pin");

    // Right PIN must succeed and complete job
    ws.send(
      JSON.stringify({
        type: "agent_approve",
        job_id: job.job_id,
        approval_id: apr.approval_id,
        approved: true,
        pin: "4321",
      })
    );
    await waitMsg((m) => m.type === "approval_result" && m.ok === true, "good pin acceptance");
    await waitMsg((m) => m.type === "card" && m.mode === "agents" && m.title === "Agent Complete", "agent complete card");

    // 4. Offline capture REST + SHA-256 receipt + idempotency
    const offBuf = Buffer.from("offline voice sample bytes");
    const sha = crypto.createHash("sha256").update(offBuf).digest("hex");
    const capBody = {
      capture_id: "cap_smoke_1",
      mode: "memo",
      recorded_at: new Date().toISOString(),
      audio_b64: offBuf.toString("base64"),
      sample_rate: 16000,
      sha256: sha,
    };
    const r1 = await fetch(`http://127.0.0.1:${PORT}/api/offline/capture`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify(capBody),
    });
    assert.equal(r1.status, 200);
    const j1 = (await r1.json()) as { ok: boolean; sha256: string; note_path: string };
    assert.equal(j1.ok, true);
    assert.equal(j1.sha256, sha);

    // Second upload with same capture_id must be idempotent
    const r2 = await fetch(`http://127.0.0.1:${PORT}/api/offline/capture`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify(capBody),
    });
    const j2 = (await r2.json()) as { note_path: string };
    assert.equal(j2.note_path, j1.note_path);

    // 5. TTS replay over WS
    ws.send(JSON.stringify({ type: "tts_replay", turn_id: "replay_1", text: "Testing audio replay." }));
    await waitMsg((m) => m.type === "tts_chunk" && m.turn_id === "replay_1" && m.final === true, "tts replay final");

    // 6. PIN brute-force lockout after 5 wrong PINs
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t4", mode: "agents", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t4", text_override: "delete temp staging files" }));
    const lockUpdate = await waitMsg(
      (m) =>
        m.type === "agent_update" &&
        Array.isArray(m.jobs) &&
        (m.jobs as Array<Record<string, unknown>>).some(
          (j) => j.status === "awaiting_approval" && j.job_id !== job.job_id
        ),
      "second awaiting_approval"
    );
    const job2 = (lockUpdate.jobs as Array<Record<string, unknown>>).find(
      (j) => j.status === "awaiting_approval" && j.job_id !== job.job_id
    )!;
    const apr2 = job2.approval as { approval_id: string };
    for (let i = 0; i < 5; i++) {
      ws.send(
        JSON.stringify({
          type: "agent_approve",
          job_id: job2.job_id,
          approval_id: apr2.approval_id,
          approved: true,
          pin: "9999",
        })
      );
    }
    const lockedRes = await waitMsg(
      (m) =>
        m.type === "approval_result" &&
        m.approval_id === apr2.approval_id &&
        typeof m.error === "string" &&
        m.error.startsWith("pin_locked_"),
      "pin lockout"
    );
    assert.equal(lockedRes.ok, false);

    // 7. Phase 2: engine switch, session turns tracking & voice/WS reset
    ws.send(JSON.stringify({ type: "set_engine", engine: "gemini" }));
    const engWelcome = await waitMsg(
      (m) => m.type === "welcome" && m.active_engine === "gemini",
      "engine switch welcome"
    );
    assert.equal(engWelcome.active_engine, "gemini");

    const hBefore = (await (await fetch(`http://127.0.0.1:${PORT}/health`, { headers: { Authorization: "Bearer tok-admin" } })).json()) as {
      session_turns: number;
      active_engine: string;
    };
    assert.ok(hBefore.session_turns >= 2, "session should retain multi-turn history");
    assert.equal(hBefore.active_engine, "gemini");

    // Voice-triggered reset
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t_reset", mode: "ask", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t_reset", text_override: "new conversation" }));
    await waitMsg((m) => m.type === "card" && m.title === "New Conversation", "voice session reset card");

    const hAfter = (await (await fetch(`http://127.0.0.1:${PORT}/health`, { headers: { Authorization: "Bearer tok-admin" } })).json()) as { session_turns: number };
    assert.equal(hAfter.session_turns, 0, "session_turns should be 0 after voice reset");

    // 8. Phase 3: Vault 2.0 appendable checklists, toggle, profile, recent list, long memo & daily digest
    const app1 = await fetch(`http://127.0.0.1:${PORT}/api/vault/append`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ folder: "lists", title: "Groceries", items: ["Oat milk", "Espresso beans"], checklist: true }),
    });
    assert.equal(app1.status, 200);
    const listNote1 = ((await app1.json()) as { note: { id: string; body: string; checklist: Array<{ checked: boolean }> } }).note;
    assert.equal(listNote1.checklist.length, 2);

    // Append another item to the same list
    const app2 = await fetch(`http://127.0.0.1:${PORT}/api/vault/append`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ folder: "lists", title: "groceries list", items: ["Sourdough"], checklist: true }),
    });
    const listNote2 = ((await app2.json()) as { note: { id: string; checklist: Array<{ lineIndex: number; checked: boolean }> } }).note;
    assert.equal(listNote2.id, listNote1.id, "fuzzy title match should append to existing Groceries list");
    assert.equal(listNote2.checklist.length, 3);

    // Toggle first checklist item
    const togRes = await fetch(`http://127.0.0.1:${PORT}/api/vault/checklist/toggle`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ note_id: listNote2.id, line_index: listNote2.checklist[0].lineIndex }),
    });
    assert.equal(togRes.status, 200);
    const togJson = (await togRes.json()) as { item: { checked: boolean } };
    assert.equal(togJson.item.checked, true);

    // Persistent memory/profile.md + deduplication
    const p1 = await fetch(`http://127.0.0.1:${PORT}/api/vault/profile`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ fact: "Prefers cortados over lattes" }),
    });
    assert.equal(((await p1.json()) as { added: boolean }).added, true);
    const p2 = await fetch(`http://127.0.0.1:${PORT}/api/vault/profile`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ fact: "Prefers cortados over lattes" }),
    });
    assert.equal(((await p2.json()) as { added: boolean }).added, false, "duplicate profile fact should be ignored");

    // Recent vault browser + Daily Digest + Long Memo
    const recentRes = await fetch(`http://127.0.0.1:${PORT}/api/vault/recent?folder=lists`, {
      headers: { Authorization: "Bearer tok-dev" },
    });
    assert.ok(((await recentRes.json()) as { notes: unknown[] }).notes.length >= 1);

    const longRes = await fetch(`http://127.0.0.1:${PORT}/api/memo/long`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ title: "Design Sync", transcript: "Discussed Phase 3 vault checklists and daily digest rollout." }),
    });
    assert.equal(longRes.status, 200);

    const digRes = await fetch(`http://127.0.0.1:${PORT}/api/vault/digest`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: "{}",
    });
    assert.equal(digRes.status, 200);
    const digNote = ((await digRes.json()) as { note: { relPath: string } }).note;
    assert.ok(digNote.relPath.startsWith("daily/"));

    // 9. Phase 4: Timer push over WS & Two-Way Live Interpreter mode
    const tmrRes = await fetch(`http://127.0.0.1:${PORT}/api/timer`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ label: "Pasta", duration_sec: 120 }),
    });
    assert.equal(tmrRes.status, 200);
    const tmrMsg = await waitMsg((m) => m.type === "timer_set" && m.label === "Pasta", "timer_set WS push");
    assert.equal(tmrMsg.duration_sec, 120);

    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t_interp", mode: "interp", sample_rate: 16000, target_lang: "Japanese" }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t_interp", text_override: "Where is the train station?" }));
    const interpCard = await waitMsg((m) => m.type === "card" && m.mode === "interp", "interp card");
    assert.ok(String(interpCard.title).includes("JAPANESE"));

    // 10. Phase 5: Switchable personas & proactive push with emotion
    ws.send(JSON.stringify({ type: "set_persona", persona: "witty" }));
    const persWelcome = await waitMsg(
      (m) => m.type === "welcome" && m.active_persona === "witty",
      "persona switch welcome"
    );
    assert.equal(persWelcome.active_persona, "witty");

    const pushRes = await fetch(`http://127.0.0.1:${PORT}/api/push`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ title: "Backup Check", body: "Nightly backup succeeded!", source: "Muse", emotion: "happy" }),
    });
    assert.equal(pushRes.status, 200);
    const pushMsg = await waitMsg((m) => m.type === "proactive_push" && m.title === "Backup Check", "proactive push");
    assert.equal(pushMsg.emotion, "happy");

    // 11. Phase 6 & 7: Bridge workspaces/workers, Companion Web UI, Pairing QR, Vault edit, Mission Control APIs
    const h6 = (await (await fetch(`http://127.0.0.1:${PORT}/health`, { headers: { Authorization: "Bearer tok-admin" } })).json()) as {
      mac_bridge_workspaces: string[];
      mac_bridge_workers: string[];
    };
    assert.ok(Array.isArray(h6.mac_bridge_workspaces) && h6.mac_bridge_workspaces.length >= 1, "bridge should report workspaces");
    assert.ok(Array.isArray(h6.mac_bridge_workers) && h6.mac_bridge_workers.includes("mac-control"), "bridge should report mac-control worker");

    const uiRes = await fetch(`http://127.0.0.1:${PORT}/`);
    assert.equal(uiRes.status, 200);
    const uiHtml = await uiRes.text();
    assert.ok(uiHtml.includes("R1 PERSONAL AI"), "Companion Web UI should be served at GET /");

    const pairRes = await fetch(`http://127.0.0.1:${PORT}/api/admin/pairing`, {
      headers: { Authorization: "Bearer tok-admin" },
    });
    assert.equal(pairRes.status, 200);
    const pairJson = (await pairRes.json()) as { qr_uri: string };
    assert.ok(pairJson.qr_uri.startsWith("r1cfg://pair?"), "pairing endpoint should return r1cfg:// QR URI");

    // Vault Markdown edit endpoint
    const editRes = await fetch(`http://127.0.0.1:${PORT}/api/vault/note/${encodeURIComponent(listNote2.id)}`, {
      method: "PUT",
      headers: { Authorization: "Bearer tok-admin", "Content-Type": "application/json" },
      body: JSON.stringify({ body: "- [x] Oat milk\n- [ ] Matcha\n" }),
    });
    assert.equal(editRes.status, 200);
    const edited = (await editRes.json()) as { ok: boolean; note: { body: string } };
    assert.equal(edited.ok, true);
    assert.ok(edited.note.body.includes("Matcha"));

    // Mission Control REST launch, cancel, and retry
    const launchRes = await fetch(`http://127.0.0.1:${PORT}/api/agents/jobs`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-admin", "Content-Type": "application/json" },
      body: JSON.stringify({ prompt: "deploy nightly release", workspace: "default", worker: "default" }),
    });
    assert.equal(launchRes.status, 200);
    const launched = (await launchRes.json()) as { ok: boolean; job: { job_id: string } };
    assert.equal(launched.ok, true);

    const cancelRes = await fetch(`http://127.0.0.1:${PORT}/api/agents/jobs/${encodeURIComponent(launched.job.job_id)}/cancel`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-admin" },
    });
    assert.equal(cancelRes.status, 200);

    const retryRes = await fetch(`http://127.0.0.1:${PORT}/api/agents/jobs/${encodeURIComponent(launched.job.job_id)}/retry`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-admin" },
    });
    assert.equal(retryRes.status, 200);
    const retried = (await retryRes.json()) as { ok: boolean; job: { job_id: string; parent_job_id?: string } };
    assert.equal(retried.ok, true);
    assert.equal(retried.job.parent_job_id, launched.job.job_id);

    // 12. Muse Phase 2: CommandGuard policy, secret masking, hash-chained ledger, telemetry & guard verify API
    const ledgerPath = path.join(TMP_VAULT, "guard-test", "guard-ledger.jsonl");
    const guard = new MuseCommandGuard(ledgerPath);
    const dAllow = guard.evaluate("vault.search", { query: "oat milk" });
    assert.equal(dAllow.action, "allow");
    const dCam = guard.evaluate("r1.camera_capture", { facing: "rear" });
    assert.equal(dCam.action, "confirm");
    assert.equal(dCam.requirePin, false);
    assert.equal(guard.evaluate("r1.location", {}).action, "allow", "city-level location is allowed");
    const dLocPrecise = guard.evaluate("r1.location", { precision: "precise" });
    assert.equal(dLocPrecise.action, "confirm", "exact location needs the owner on the R1");
    assert.equal(dLocPrecise.requirePin, false);
    const dBlocked = guard.evaluate("vault.read", { path: "muse-state/pairing.json" });
    assert.equal(dBlocked.action, "block");
    const okRec = guard.record(
      "r1.notify",
      { body: "Bearer sk-secret-token-1234567890" },
      dAllow,
      "auto"
    );
    assert.equal(okRec, true);
    const ledgerCheck = MuseCommandGuard.verifyLedger(ledgerPath);
    assert.equal(ledgerCheck.ok, true, "hash-chained guard ledger must verify");
    assert.equal(ledgerCheck.count, 1);
    const rawLedger = fs.readFileSync(ledgerPath, "utf8");
    assert.ok(!rawLedger.includes("sk-secret-token-1234567890"), "secrets must be redacted from guard ledger");

    ws.send(JSON.stringify({
      type: "device_telemetry",
      battery_pct: 84,
      charging: true,
      wifi_rssi: -52,
      volume_pct: 60,
      active_mode: "ask",
    }));
    const guardVerifyRes = await fetch(`http://127.0.0.1:${PORT}/api/muse/guard/verify`, {
      headers: { Authorization: "Bearer tok-admin" },
    });
    assert.equal(guardVerifyRes.status, 200);
    const guardVerifyJson = (await guardVerifyRes.json()) as { ok: boolean };
    assert.equal(guardVerifyJson.ok, true);

    ws.close();

    // 13. Push acks: a briefing sent to a device that announced push_ack but
    //     dropped before confirming is re-queued and delivered on reconnect;
    //     a confirmed one is not delivered again.
    const connectDevice = async (caps: string[] = ["push_ack"], extraHello: Record<string, unknown> = {}) => {
      const sock = new WebSocket(`ws://127.0.0.1:${PORT}/ws/device`, { headers: { Authorization: "Bearer tok-dev" } });
      const inbox: Array<Record<string, unknown>> = [];
      const binary: Buffer[] = [];
      sock.on("message", (d, isBinary) => {
        if (isBinary) binary.push(Buffer.isBuffer(d) ? d : Buffer.from(d as ArrayBuffer));
        else inbox.push(JSON.parse(d.toString("utf8")));
      });
      await new Promise<void>((resolve, reject) => {
        sock.on("open", () => resolve());
        sock.on("error", reject);
      });
      sock.send(JSON.stringify({ type: "hello", device_id: "smoke", app_version: 99, modes: ["ask"], caps, ...extraHello }));
      const waitIn = async (pred: (m: Record<string, unknown>) => boolean, label: string, tries = 40) => {
        for (let i = 0; i < tries; i++) {
          const hit = inbox.find(pred);
          if (hit) return hit;
          await new Promise((r) => setTimeout(r, 100));
        }
        throw new Error(`timeout waiting for ${label}`);
      };
      return { sock, inbox, binary, waitIn };
    };
    const closed = (sock: WebSocket) => new Promise<void>((r) => { sock.on("close", () => r()); sock.close(); });
    const isAckPush = (m: Record<string, unknown>) => m.type === "proactive_push" && m.title === "Ack Check";

    const d1 = await connectDevice();
    await new Promise((r) => setTimeout(r, 200));
    const ackPushRes = await fetch(`http://127.0.0.1:${PORT}/api/push`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ title: "Ack Check", body: "Delivered once, for sure.", source: "Muse", emotion: "calm" }),
    });
    assert.equal(ackPushRes.status, 200);
    await d1.waitIn(isAckPush, "push before drop");
    await closed(d1.sock); // dropped without push_ack

    const d2 = await connectDevice();
    const redelivered = await d2.waitIn(isAckPush, "re-delivered unconfirmed push");
    d2.sock.send(JSON.stringify({ type: "push_ack", id: redelivered.id }));
    await new Promise((r) => setTimeout(r, 200));
    await closed(d2.sock);

    const d3 = await connectDevice();
    await new Promise((r) => setTimeout(r, 800));
    assert.ok(!d3.inbox.some(isAckPush), "a confirmed push must not be delivered again");
    assert.ok(!d3.inbox.some((m) => m.type === "turn_state" && m.state === "lost"), "no lost turn without active_turn");
    await closed(d3.sock);

    // A device that reconnects still waiting on a turn the gateway doesn't have
    // (e.g. the gateway restarted mid-turn) is told it was lost, so it stops "working".
    const dLost = await connectDevice(["push_ack"], { active_turn: "turn_gone12345" });
    const lost = await dLost.waitIn(
      (m) => m.type === "turn_state" && m.turn_id === "turn_gone12345" && m.state === "lost",
      "lost turn notice"
    );
    assert.match(String(lost.error), /Ask again/);
    await closed(dLost.sock);

    // Publishing an OTA while the R1 is connected tells it right away (welcome
    // carries latest_ota), instead of waiting for the next reconnect.
    const dOta = await connectDevice();
    await new Promise((r) => setTimeout(r, 400));
    const otaDir = path.join(TMP_STATE, "ota");
    fs.mkdirSync(otaDir, { recursive: true });
    fs.writeFileSync(
      path.join(otaDir, "latest.json"),
      JSON.stringify({ versionCode: 777, versionName: "7.7.7", sha256: "ab".repeat(32), size: 1, url: "/api/ota/home.apk", notes: "smoke", published_at: new Date().toISOString() })
    );
    const otaWelcome = await dOta.waitIn(
      (m) => m.type === "welcome" && (m.latest_ota as { versionCode?: number } | null)?.versionCode === 777,
      "welcome announcing the new OTA"
    );
    assert.equal((otaWelcome.latest_ota as { versionName: string }).versionName, "7.7.7");
    await closed(dOta.sock);

    // A new socket replacing one that never closed (half-open on the gateway
    // side) still gets the unconfirmed push right away.
    const d4 = await connectDevice();
    await new Promise((r) => setTimeout(r, 200));
    await fetch(`http://127.0.0.1:${PORT}/api/push`, {
      method: "POST",
      headers: { Authorization: "Bearer tok-dev", "Content-Type": "application/json" },
      body: JSON.stringify({ title: "Stranded Check", body: "Reconnect before close.", source: "Muse", emotion: "calm" }),
    });
    await d4.waitIn((m) => m.type === "proactive_push" && m.title === "Stranded Check", "push on first socket");
    const d5 = await connectDevice(); // d4 is never closed by us
    const again = await d5.waitIn((m) => m.type === "proactive_push" && m.title === "Stranded Check", "push on replacing socket");
    d5.sock.send(JSON.stringify({ type: "push_ack", id: again.id }));
    await new Promise((r) => setTimeout(r, 200));
    d4.sock.terminate();
    await closed(d5.sock);

    // 14. Binary audio: welcome announces bin_audio, a bin_tts device sends turn
    //     audio as 0x55 frames and gets TTS back as 0x54 frames + a JSON final.
    const b1 = await connectDevice(["bin_tts"]);
    const binWelcome = await b1.waitIn((m) => m.type === "welcome", "welcome");
    assert.ok(Array.isArray(binWelcome.caps) && (binWelcome.caps as string[]).includes("bin_audio"));
    const tid = "tbin1";
    b1.sock.send(JSON.stringify({ type: "turn_start", turn_id: tid, mode: "ask", sample_rate: 16000 }));
    const idBuf = Buffer.from(tid, "utf8");
    b1.sock.send(Buffer.concat([Buffer.from([0x55, idBuf.length]), idBuf, Buffer.alloc(3200, 0x11)]), { binary: true });
    b1.sock.send(JSON.stringify({ type: "turn_end", turn_id: tid }));
    await b1.waitIn((m) => m.type === "tts_chunk" && m.turn_id === tid && m.final === true, "binary turn final marker", 80);
    assert.ok(!b1.inbox.some((m) => m.type === "tts_chunk" && m.turn_id === tid && m.final !== true),
      "a bin_tts device gets no base64 TTS chunks");
    const ttsFrames = b1.binary.filter((f) => f[0] === 0x54);
    assert.ok(ttsFrames.length > 0, "TTS arrives as 0x54 frames");
    const f0 = ttsFrames[0];
    assert.equal(f0.subarray(2, 2 + f0[1]).toString("utf8"), tid, "frame carries the turn id");
    await closed(b1.sock);

    // 15. Privacy page + History page + engine badge on cards.
    const askCard = messages.find((m) => m.type === "card" && m.mode === "ask") as { meta?: { engine?: string } } | undefined;
    assert.ok(askCard?.meta?.engine, "cards carry the answering engine");
    const privRes = await fetch(`http://127.0.0.1:${PORT}/api/privacy/today`, { headers: { Authorization: "Bearer tok-dev" } });
    assert.equal(privRes.status, 200);
    const priv = (await privRes.json()) as { ok: boolean; date: string; providers: Record<string, { requests: number }>; stays_local: string[] };
    assert.ok(priv.ok && priv.date && priv.stays_local.length > 0);
    assert.ok(priv.stays_local.includes("Muse (Meta) can read only: lists, memos"), "privacy page shows the Muse vault scope");
    // The mock provider sends nothing anywhere, so nothing may be counted.
    assert.equal(Object.keys(priv.providers).length, 0, "mock provider: no egress recorded");
    const noAuth = await fetch(`http://127.0.0.1:${PORT}/api/privacy/today`);
    assert.equal(noAuth.status, 401, "privacy page needs a token");
    const bareHealth = (await (await fetch(`http://127.0.0.1:${PORT}/health`)).json()) as Record<string, unknown>;
    assert.deepEqual(Object.keys(bareHealth), ["ok"], "health without a token shows liveness only");
    const ledRes = await fetch(`http://127.0.0.1:${PORT}/api/ledger?limit=20`, { headers: { Authorization: "Bearer tok-dev" } });
    const led = (await ledRes.json()) as { ok: boolean; entries: Array<{ ts: string; kind: string; outcome: string }> };
    assert.ok(led.ok && led.entries.length > 0, "history lists decisions");
    assert.ok(led.entries.some((e) => e.kind === "agent_job"), "history includes agent jobs");
    for (let i = 1; i < led.entries.length; i++) assert.ok(led.entries[i - 1].ts >= led.entries[i].ts, "newest first");

    // 16. Personal briefing (REST + WS request_brief), tts_sentence ordering, and whisper + reply_to turns.
    const briefDevRes = await fetch(`http://127.0.0.1:${PORT}/api/brief?reason=manual`, {
      headers: { Authorization: "Bearer tok-dev" },
    });
    assert.equal(briefDevRes.status, 200, "GET /api/brief with device token should return 200");
    const briefDev = (await briefDevRes.json()) as { ok: boolean; briefing?: { tag?: string; body?: string; prop?: string } };
    assert.equal(briefDev.ok, true);
    assert.ok(briefDev.briefing && typeof briefDev.briefing.tag === "string" && typeof briefDev.briefing.body === "string");

    const briefAdminRes = await fetch(`http://127.0.0.1:${PORT}/api/brief`, {
      headers: { Authorization: "Bearer tok-admin" },
    });
    assert.equal(briefAdminRes.status, 200, "GET /api/brief with admin token should return 200");
    const briefAdmin = (await briefAdminRes.json()) as { ok: boolean; briefing?: Record<string, unknown> };
    assert.equal(briefAdmin.ok, true);
    assert.ok(briefAdmin.briefing, "GET /api/brief should include briefing object");

    const w1 = await connectDevice([]);
    await w1.waitIn((m) => m.type === "welcome", "w1 welcome");

    w1.sock.send(JSON.stringify({ type: "request_brief", reason: "manual" }));
    const briefPush = await w1.waitIn(
      (m) => m.type === "proactive_push" && typeof m.id === "string" && m.id.startsWith("brief_"),
      "manual request_brief proactive_push"
    );
    assert.ok(typeof briefPush.title === "string" && briefPush.title.length > 0, "brief push must have title");
    assert.ok(typeof briefPush.body === "string" && briefPush.body.length > 0, "brief push must have body");
    assert.ok(typeof briefPush.prop === "string" && briefPush.prop.length > 0, "brief push must have prop");

    w1.sock.send(
      JSON.stringify({
        type: "turn_start",
        turn_id: "t_whisper",
        mode: "ask",
        sample_rate: 16000,
        whisper: true,
        reply_to: { source: "Edison", title: "MORNING BRIEF", snippet: "Check tests" },
      })
    );
    w1.sock.send(
      JSON.stringify({
        type: "turn_end",
        turn_id: "t_whisper",
        whisper: true,
        text_override: "Got it, thanks",
      })
    );
    await w1.waitIn((m) => m.type === "card" && m.mode === "ask", "whisper reply card");
    await w1.waitIn((m) => m.type === "tts_chunk" && m.turn_id === "t_whisper" && m.final === true, "whisper tts final");
    const wSentenceIdx = w1.inbox.findIndex((m) => m.type === "tts_sentence" && m.turn_id === "t_whisper");
    const wChunkIdx = w1.inbox.findIndex((m) => m.type === "tts_chunk" && m.turn_id === "t_whisper");
    assert.ok(wSentenceIdx >= 0 && wChunkIdx > wSentenceIdx, "whisper turn must emit tts_sentence before tts_chunk");
    assert.ok(!w1.inbox.some((m) => m.type === "error"), "whisper + reply_to turn must not emit errors");
    await closed(w1.sock);

    // 17. End-to-End Living HUD WebSocket Integration (`caps: ["hud_v1"]` -> initial `hud_state` -> `hud_action` mutations)
    const hudClient = await connectDevice(["hud_v1", "push_ack"]);
    const hudWelcome = await hudClient.waitIn((m) => m.type === "welcome", "hudClient welcome");
    assert.ok(
      Array.isArray(hudWelcome.caps) && (hudWelcome.caps as string[]).includes("hud_v1"),
      "welcome must announce hud_v1 capability"
    );
    const initialHud = await hudClient.waitIn((m) => m.type === "hud_state", "initial hud_state on connect");
    assert.equal(initialHud.version, 1);
    assert.equal(initialHud.focus, null);
    assert.ok(typeof initialHud.greeting === "string" && initialHud.greeting.length > 0);

    const nextHudAfter = async (sendFn: () => void, pred: (m: Record<string, unknown>) => boolean, label: string) => {
      const startIdx = hudClient.inbox.length;
      sendFn();
      for (let i = 0; i < 50; i++) {
        const hit = hudClient.inbox.slice(startIdx).find((m) => m.type === "hud_state" && pred(m));
        if (hit) return hit;
        await new Promise((r) => setTimeout(r, 100));
      }
      throw new Error(`timeout waiting for hud_state (${label})`);
    };

    // Seed a task, a habit, and an independent kitchen timer over live WS reflex turns
    const hudAfterTaskSeed = await nextHudAfter(
      () => {
        hudClient.sock.send(JSON.stringify({ type: "turn_start", turn_id: "t_hud_task", mode: "ask", sample_rate: 16000 }));
        hudClient.sock.send(
          JSON.stringify({ type: "turn_end", turn_id: "t_hud_task", text_override: "Add Ship Stark HUD to my list" })
        );
      },
      (m) => Array.isArray(m.tasks) && (m.tasks as Array<{ title: string }>).some((t) => t.title === "Ship Stark HUD"),
      "task seed via reflex turn"
    );
    await hudClient.waitIn((m) => m.type === "turn_state" && m.turn_id === "t_hud_task" && m.state === "done", "t_hud_task done");
    const seededTask = (hudAfterTaskSeed.tasks as Array<{ id: string; title: string; done: boolean }>).find(
      (t) => t.title === "Ship Stark HUD"
    )!;
    assert.equal(seededTask.done, false);

    const hudAfterHabitSeed = await nextHudAfter(
      () => {
        hudClient.sock.send(JSON.stringify({ type: "turn_start", turn_id: "t_hud_hab", mode: "ask", sample_rate: 16000 }));
        hudClient.sock.send(
          JSON.stringify({ type: "turn_end", turn_id: "t_hud_hab", text_override: "Track daily Meditation habit" })
        );
      },
      (m) => Array.isArray(m.habits) && (m.habits as Array<{ name: string }>).some((h) => h.name === "Meditation"),
      "habit seed via reflex turn"
    );
    await hudClient.waitIn((m) => m.type === "turn_state" && m.turn_id === "t_hud_hab" && m.state === "done", "t_hud_hab done");
    const seededHabit = (
      hudAfterHabitSeed.habits as Array<{ id: string; name: string; done_today: boolean; streak: number }>
    ).find((h) => h.name === "Meditation")!;
    assert.equal(seededHabit.done_today, false);
    assert.equal(seededHabit.streak, 0);

    // Verify GET /api/brief includes Life-OS tasks & habits
    const lifeBriefRes = await fetch(`http://127.0.0.1:${PORT}/api/brief?reason=manual`, {
      headers: { Authorization: "Bearer tok-dev" },
    });
    const lifeBriefJson = (await lifeBriefRes.json()) as { ok: boolean; briefing: { body: string } };
    assert.ok(lifeBriefJson.briefing.body.includes("Ship Stark HUD"), "GET /api/brief must include Life-OS tasks");

    // (a) hud_action: start_focus
    const hudAfterFocusStart = await nextHudAfter(
      () =>
        hudClient.sock.send(
          JSON.stringify({ type: "hud_action", action: "start_focus", target_id: "Reactor Calibration" })
        ),
      (m) => Boolean(m.focus && (m.focus as { label?: string }).label === "Reactor Calibration"),
      "hud_action start_focus"
    );
    const activeFocus = hudAfterFocusStart.focus as { id: string; label: string; duration_sec: number };
    assert.equal(activeFocus.duration_sec, 1500);
    assert.ok(
      (hudAfterFocusStart.timers as Array<{ label: string }>).some((t) => t.label === "Focus: Reactor Calibration"),
      "start_focus tracks hardware focus timer in hud_state"
    );

    // (b) hud_action: toggle_task (open -> done)
    const hudAfterTaskToggle = await nextHudAfter(
      () => hudClient.sock.send(JSON.stringify({ type: "hud_action", action: "toggle_task", target_id: seededTask.id })),
      (m) =>
        Array.isArray(m.tasks) &&
        (m.tasks as Array<{ id: string; done: boolean }>).some((t) => t.id === seededTask.id && t.done === true),
      "hud_action toggle_task"
    );
    assert.equal(hudAfterTaskToggle.open_task_count, 0);

    // (c) hud_action: checkin_habit
    const hudAfterHabitCheckin = await nextHudAfter(
      () =>
        hudClient.sock.send(JSON.stringify({ type: "hud_action", action: "checkin_habit", target_id: seededHabit.id })),
      (m) =>
        Array.isArray(m.habits) &&
        (m.habits as Array<{ id: string; done_today: boolean; streak: number }>).some(
          (h) => h.id === seededHabit.id && h.done_today === true && h.streak === 1
        ),
      "hud_action checkin_habit"
    );
    assert.equal(hudAfterHabitCheckin.habits_done_today, 1);

    // (d) hud_action: stop_focus (clears focus + focus timer while preserving earlier Pasta timer from step 9!)
    const hudAfterFocusStop = await nextHudAfter(
      () => hudClient.sock.send(JSON.stringify({ type: "hud_action", action: "stop_focus", target_id: activeFocus.id })),
      (m) => m.focus === null,
      "hud_action stop_focus"
    );
    assert.ok(
      !(hudAfterFocusStop.timers as Array<{ label: string }>).some((t) => t.label === "Focus: Reactor Calibration"),
      "stop_focus removes focus timer"
    );
    assert.ok(
      (hudAfterFocusStop.timers as Array<{ label: string }>).some((t) => t.label === "Pasta"),
      "stop_focus preserves unrelated active Pasta timer"
    );

    // (e) hud_action: refresh
    const hudAfterRefresh = await nextHudAfter(
      () => hudClient.sock.send(JSON.stringify({ type: "hud_action", action: "refresh" })),
      (m) => m.habits_done_today === 1 && m.open_task_count === 0 && m.focus === null,
      "hud_action refresh"
    );
    assert.equal(hudAfterRefresh.version, 1);

    // Also verify TTS replay strips markdown cleanly from spoken tts_sentence
    const replayStartIdx = hudClient.inbox.length;
    hudClient.sock.send(
      JSON.stringify({
        type: "tts_replay",
        turn_id: "replay_md_clean",
        text: "## Digest\n- [ ] Ship **Stark HUD** with `hud_v1`!",
      })
    );
    await hudClient.waitIn(
      (m) => m.type === "tts_chunk" && m.turn_id === "replay_md_clean" && m.final === true,
      "markdown tts_replay final"
    );
    const replaySentence = hudClient.inbox
      .slice(replayStartIdx)
      .find((m) => m.type === "tts_sentence" && m.turn_id === "replay_md_clean") as { text?: string } | undefined;
    assert.ok(replaySentence?.text && !replaySentence.text.includes("**") && !replaySentence.text.includes("`"));
    assert.ok(replaySentence?.text?.includes("Ship Stark HUD with hud_v1!"));
    await closed(hudClient.sock);

    console.log("SMOKE TEST PASSED: All phases + Living HUD E2E + Muse Phase 2 CommandGuard verified!");
  } finally {
    gw.kill();
    br.kill();
    fs.rmSync(TMP_VAULT, { recursive: true, force: true });
    fs.rmSync(TMP_STATE, { recursive: true, force: true });
  }
}

run().catch((err) => {
  console.error("SMOKE TEST FAILED:", err);
  process.exit(1);
});
