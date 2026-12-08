import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { AgentJob } from "../../shared/protocol.js";
import { buildPersonalBriefing } from "./briefing.js";
import { LifeOsStore } from "./life_os.js";
import { VaultStore } from "./vault.js";

function makeVault(): { vault: VaultStore; cleanup: () => void } {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-brief-"));
  const vault = new VaultStore(dir);
  return {
    vault,
    cleanup: () => {
      try {
        vault.db.close();
      } catch {}
      fs.rmSync(dir, { recursive: true, force: true });
    },
  };
}

// 1. Empty vault: time-of-day tags, catchup override, calm fallback, prop="none"
{
  const { vault, cleanup } = makeVault();
  try {
    const base = {
      vault,
      museName: "Edison",
      museConnected: true,
      macBridgeOnline: true,
      timeZone: "UTC",
    };

    const morning = buildPersonalBriefing({ ...base, now: new Date("2026-05-01T08:30:00Z") });
    assert.equal(morning.tag, "MORNING BRIEF");
    assert.equal(morning.prop, "none");
    assert.equal(morning.emotion, "happy");
    assert.ok(morning.body.includes("All clear — nothing urgent in your vault."));
    assert.ok(morning.spoken.length > 0 && morning.spoken.length <= 220);

    const afternoon = buildPersonalBriefing({ ...base, now: new Date("2026-05-01T14:15:00Z") });
    assert.equal(afternoon.tag, "AFTERNOON PULSE");
    assert.equal(afternoon.prop, "none");
    assert.equal(afternoon.emotion, "neutral");

    const evening = buildPersonalBriefing({ ...base, now: new Date("2026-05-01T21:00:00Z") });
    assert.equal(evening.tag, "EVENING RECAP");
    assert.equal(evening.prop, "none");
    assert.equal(evening.emotion, "neutral");

    const lateNight = buildPersonalBriefing({ ...base, now: new Date("2026-05-01T02:00:00Z") });
    assert.equal(lateNight.tag, "EVENING RECAP");

    const catchup = buildPersonalBriefing({
      ...base,
      reason: "catchup",
      now: new Date("2026-05-01T09:00:00Z"),
    });
    assert.equal(catchup.tag, "WELCOME BACK");
    assert.equal(catchup.prop, "none");

    // Timezone check: 14:00 UTC is 09:00 in America/Chicago (CDT) -> MORNING BRIEF
    const chicagoMorning = buildPersonalBriefing({
      ...base,
      timeZone: "America/Chicago",
      now: new Date("2026-05-01T14:00:00Z"),
    });
    assert.equal(chicagoMorning.tag, "MORNING BRIEF");
  } finally {
    cleanup();
  }
}

// 2. Open checklist extraction + recent 24h memos/vision -> prop="notetaker"
{
  const { vault, cleanup } = makeVault();
  try {
    const now = new Date("2026-05-01T15:00:00Z");
    vault.saveNote({
      folder: "lists",
      title: "Errands",
      body: [
        "- [x] Already finished item",
        "- [ ] Buy oat milk",
        "- [ ] Mail passport renewal",
        "- [ ] Book dentist appointment",
        "- [ ] Water balcony plants",
      ].join("\n"),
      createdAt: "2026-04-20T10:00:00Z",
    });

    // Recent memo (2h ago) & old memo (3 days ago)
    vault.saveNote({
      folder: "memos",
      title: "Coffee shop idea",
      body: "Try cold brew tonic.",
      createdAt: "2026-05-01T13:00:00Z",
    });
    vault.saveNote({
      folder: "vision",
      title: "Whiteboard architecture",
      body: "Diagram of gateway flow.",
      createdAt: "2026-05-01T14:30:00Z",
    });
    vault.saveNote({
      folder: "memos",
      title: "Stale memo",
      body: "Old note.",
      createdAt: "2026-04-27T10:00:00Z",
    });

    const brief = buildPersonalBriefing({
      vault,
      museName: "Edison",
      museConnected: true,
      macBridgeOnline: false,
      timeZone: "UTC",
      now,
    });

    assert.equal(brief.tag, "AFTERNOON PULSE");
    assert.equal(brief.prop, "notetaker");
    assert.equal(brief.emotion, "neutral");
    assert.ok(brief.body.includes("Open tasks (4) (+1 more):"), `unexpected body:\n${brief.body}`);
    assert.ok(brief.body.includes("Buy oat milk"));
    assert.ok(brief.body.includes("Mail passport renewal"));
    assert.ok(!brief.body.includes("Already finished item"));
    assert.ok(brief.body.includes("2 captures in 24h — Whiteboard architecture"));
    assert.ok(brief.body.split("\n").length <= 6);
    assert.ok(brief.spoken.length <= 220);
  } finally {
    cleanup();
  }
}

// 3. Agent jobs: awaiting_approval -> prop="laptop", emotion="focused"; recent done -> prop="laptop", emotion="happy"
{
  const { vault, cleanup } = makeVault();
  try {
    const now = new Date("2026-05-01T15:00:00Z");

    const doneJob: AgentJob = {
      job_id: "job_done_1",
      prompt: "Run unit tests",
      worker: "codex",
      status: "done",
      summary: "All 42 tests passed",
      created_at: "2026-05-01T12:00:00Z",
      updated_at: "2026-05-01T14:00:00Z",
    };
    vault.upsertJob(doneJob);

    const doneBrief = buildPersonalBriefing({
      vault,
      museName: "Edison",
      museConnected: true,
      macBridgeOnline: true,
      timeZone: "UTC",
      now,
    });
    assert.equal(doneBrief.prop, "laptop");
    assert.equal(doneBrief.emotion, "happy");
    assert.ok(doneBrief.body.includes("1 Mac job done: All 42 tests passed"));

    const approvalJob: AgentJob = {
      job_id: "job_wait_1",
      prompt: "Deploy staging",
      worker: "claude",
      status: "awaiting_approval",
      summary: "Ready to push staging",
      created_at: "2026-05-01T14:30:00Z",
      updated_at: "2026-05-01T14:45:00Z",
    };
    vault.upsertJob(approvalJob);

    const waitBrief = buildPersonalBriefing({
      vault,
      museName: "Edison",
      museConnected: true,
      macBridgeOnline: true,
      timeZone: "UTC",
      now,
    });
    assert.equal(waitBrief.prop, "laptop");
    assert.equal(waitBrief.emotion, "focused");
    assert.ok(waitBrief.body.includes("1 Mac job needs approval: Ready to push staging"));
    assert.ok(waitBrief.spoken.length <= 220);
  } finally {
    cleanup();
  }
}

// 4. Stale finished jobs (>24h old) do not trigger "laptop"
{
  const { vault, cleanup } = makeVault();
  try {
    const now = new Date("2026-05-05T15:00:00Z");
    vault.upsertJob({
      job_id: "job_old",
      prompt: "Old build",
      worker: "codex",
      status: "done",
      summary: "Old summary",
      created_at: "2026-05-01T10:00:00Z",
      updated_at: "2026-05-01T11:00:00Z",
    });

    const brief = buildPersonalBriefing({
      vault,
      museName: "Edison",
      museConnected: true,
      macBridgeOnline: true,
      timeZone: "UTC",
      now,
    });
    assert.equal(brief.prop, "none");
    assert.ok(brief.body.includes("All clear — nothing urgent in your vault."));
  } finally {
    cleanup();
  }
}

// 5. LifeOsStore enrichment: blends prioritized tasks, habit streaks, active focus, and goals
{
  const { vault, cleanup } = makeVault();
  try {
    const now = new Date("2026-05-01T08:30:00Z");
    const lifeOs = new LifeOsStore(vault, "UTC");
    lifeOs.addTask({ title: "Ship Jarvis OS", priority: "high", now });
    const h = lifeOs.addHabit({ name: "Meditate", now });
    lifeOs.checkinHabit(h.id, now);
    lifeOs.addGoal({ title: "Run half marathon", domain: "health", progress_pct: 55, now });
    lifeOs.startFocus("Core HUD", 1500, now.getTime());

    const brief = buildPersonalBriefing({
      vault,
      lifeOs,
      museName: "Jarvis",
      museConnected: true,
      macBridgeOnline: true,
      timeZone: "UTC",
      now,
    });

    assert.equal(brief.tag, "MORNING BRIEF");
    assert.equal(brief.emotion, "focused");
    assert.ok(brief.headline.length > 0 && brief.headline.length <= 56);
    assert.ok(brief.body.includes("Focus active: Core HUD"));
    assert.ok(brief.body.includes("Ship Jarvis OS"));
    assert.ok(brief.body.includes("Habits: 1/1 today"));
    assert.ok(brief.body.split("\n").length <= 6);
    assert.ok(brief.spoken.length > 0 && brief.spoken.length <= 220);
  } finally {
    cleanup();
  }
}

console.log("test_briefing: PASS");
