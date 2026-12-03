import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import WebSocket from "ws";

const ROOT = path.resolve(import.meta.dirname, "../..");
const TMP_VAULT = path.join(ROOT, ".tmp-smoke-vault");
fs.rmSync(TMP_VAULT, { recursive: true, force: true });

const PORT = 18787;
const ENV = {
  ...process.env,
  PORT: String(PORT),
  HOST: "127.0.0.1",
  GEMINI_API_KEY: "",
  VAULT_DIR: TMP_VAULT,
  DEVICE_TOKEN: "tok-dev",
  BRIDGE_TOKEN: "tok-bridge",
  ADMIN_TOKEN: "tok-admin",
  APPROVAL_PIN: "4321",
  GATEWAY_WS_URL: `ws://127.0.0.1:${PORT}/ws/bridge`,
};

async function waitForHealth(requireBridge = false): Promise<void> {
  for (let i = 0; i < 60; i++) {
    try {
      const r = await fetch(`http://127.0.0.1:${PORT}/health`);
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

    // 3. Risky Agent turn -> PIN rejection then PIN approval -> job completes
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t3", mode: "agents", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t3", text_override: "deploy staging build" }));
    const approvalUpdate = await waitMsg(
      (m) =>
        m.type === "agent_update" &&
        Array.isArray(m.jobs) &&
        (m.jobs as Array<Record<string, unknown>>).some((j) => j.status === "awaiting_approval"),
      "awaiting_approval"
    );
    const job = (approvalUpdate.jobs as Array<Record<string, unknown>>).find((j) => j.status === "awaiting_approval")!;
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
    ws.send(JSON.stringify({ type: "set_engine", engine: "edison" }));
    const engWelcome = await waitMsg(
      (m) => m.type === "welcome" && m.active_engine === "edison",
      "engine switch welcome"
    );
    assert.equal(engWelcome.active_engine, "edison");

    const hBefore = (await (await fetch(`http://127.0.0.1:${PORT}/health`)).json()) as {
      session_turns: number;
      active_engine: string;
    };
    assert.ok(hBefore.session_turns >= 2, "session should retain multi-turn history");
    assert.equal(hBefore.active_engine, "edison");

    // Voice-triggered reset
    ws.send(JSON.stringify({ type: "turn_start", turn_id: "t_reset", mode: "ask", sample_rate: 16000 }));
    ws.send(JSON.stringify({ type: "turn_end", turn_id: "t_reset", text_override: "new conversation" }));
    await waitMsg((m) => m.type === "card" && m.title === "New Conversation", "voice session reset card");

    const hAfter = (await (await fetch(`http://127.0.0.1:${PORT}/health`)).json()) as { session_turns: number };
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

    ws.close();
    console.log("SMOKE TEST PASSED: Phases 1-5 (WS, Vault 2.0, Timers, Interpreter, Personas, Proactive Push + Emotions, PIN lockout, engine switch, session memory, offline sync)!");
  } finally {
    gw.kill();
    br.kill();
    fs.rmSync(TMP_VAULT, { recursive: true, force: true });
  }
}

run().catch((err) => {
  console.error("SMOKE TEST FAILED:", err);
  process.exit(1);
});
