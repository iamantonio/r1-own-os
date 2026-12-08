import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { AgentJob } from "../../shared/protocol.js";
import { LifeOsStore } from "./life_os.js";
import { VaultStore } from "./vault.js";

function makeStore(timeZone = "UTC"): { vault: VaultStore; lifeOs: LifeOsStore; dir: string; cleanup: () => void } {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-life-os-"));
  const vault = new VaultStore(dir);
  const lifeOs = new LifeOsStore(vault, timeZone);
  return {
    vault,
    lifeOs,
    dir,
    cleanup: () => {
      try {
        vault.db.close();
      } catch {}
      fs.rmSync(dir, { recursive: true, force: true });
    },
  };
}

// 1. Tasks CRUD, priority sorting, toggle, overdue, and Markdown mirroring
{
  const { lifeOs, dir, cleanup } = makeStore("UTC");
  try {
    const now = new Date("2026-05-10T15:00:00Z");
    const tLow = lifeOs.addTask({ title: "Organize cables", priority: "low", now });
    const tHigh = lifeOs.addTask({
      title: "Ship Jarvis HUD",
      priority: "high",
      due_at: "2026-05-09",
      project: "r1",
      now,
    });
    const tMed = lifeOs.addTask({ title: "Buy espresso beans", priority: "medium", now });

    const open = lifeOs.listTasks({ status: "open" });
    assert.equal(open.length, 3);
    assert.equal(open[0].id, tHigh.id, "high-priority task sorts first");
    assert.equal(open[1].id, tMed.id);
    assert.equal(open[2].id, tLow.id);

    const overdue = lifeOs.listOverdueTasks(now);
    assert.equal(overdue.length, 1);
    assert.equal(overdue[0].id, tHigh.id);

    // Reprioritize & toggle
    const repri = lifeOs.reprioritizeTask("espresso", "high");
    assert.equal(repri?.priority, 1);

    const toggledDone = lifeOs.toggleTask(tLow.id, now);
    assert.equal(toggledDone?.status, "done");
    assert.equal(lifeOs.listCompletedToday(now).length, 1);

    const toggledOpen = lifeOs.toggleTask(tLow.id, now);
    assert.equal(toggledOpen?.status, "open");

    const completed = lifeOs.completeTask("Ship Jarvis", now);
    assert.equal(completed?.status, "done");

    assert.equal(lifeOs.deleteTask(tLow.id), true);

    // Verify Markdown mirror
    const tasksMd = fs.readFileSync(path.join(dir, "life", "tasks.md"), "utf8");
    assert.ok(tasksMd.includes("Buy espresso beans"));
    assert.ok(tasksMd.includes("- [x] Ship Jarvis HUD"));
  } finally {
    cleanup();
  }
}

// 2. Habits: check-in, idempotency, consecutive streaks, weekday rollover, and broken streaks
{
  const { lifeOs, dir, cleanup } = makeStore("UTC");
  try {
    const day1 = new Date("2026-05-07T09:00:00Z"); // Thursday
    const day2 = new Date("2026-05-08T09:00:00Z"); // Friday
    const day5Mon = new Date("2026-05-11T09:00:00Z"); // Monday
    const day8 = new Date("2026-05-14T09:00:00Z"); // Thursday (missed 2 days)

    const daily = lifeOs.addHabit({ name: "Meditate", cadence: "daily", now: day1 });
    const weekday = lifeOs.addHabit({ name: "Standup prep", cadence: "weekday", now: day1 });

    // Day 1 check-in
    const c1 = lifeOs.checkinHabit(daily.id, day1);
    assert.equal(c1?.alreadyDone, false);
    assert.equal(c1?.habit.streak, 1);

    // Same-day idempotency
    const c1Again = lifeOs.checkinHabit("Meditate", day1);
    assert.equal(c1Again?.alreadyDone, true);
    assert.equal(c1Again?.habit.streak, 1);

    // Day 2 consecutive check-in
    const c2 = lifeOs.checkinHabit(daily.id, day2);
    assert.equal(c2?.habit.streak, 2);
    assert.equal(c2?.habit.best_streak, 2);

    // Weekday habit checked in Friday -> still alive on Monday!
    lifeOs.checkinHabit(weekday.id, day1);
    lifeOs.checkinHabit(weekday.id, day2);
    const monCheck = lifeOs.checkinHabit(weekday.id, day5Mon);
    assert.equal(monCheck?.habit.streak, 3, "weekday streak survives weekend");

    // Daily habit missed Sat/Sun -> effective streak resets on Monday
    const dailyOnMon = lifeOs.findHabit(daily.id, day5Mon);
    assert.equal(dailyOnMon?.streak, 0, "missed daily streak resets to 0");
    assert.equal(dailyOnMon?.best_streak, 2, "best_streak preserved");

    // Check habitsAtRisk on Tuesday for weekday habit (streak=3, not done Tuesday)
    const day6Tue = new Date("2026-05-12T18:30:00Z");
    const atRisk = lifeOs.habitsAtRisk(day6Tue, 3);
    assert.equal(atRisk.length, 1);
    assert.equal(atRisk[0].name, "Standup prep");

    // After missing several days, check-in starts fresh at 1
    const reset = lifeOs.checkinHabit(weekday.id, day8);
    assert.equal(reset?.habit.streak, 1);
    assert.equal(reset?.habit.best_streak, 3);

    const habitsMd = fs.readFileSync(path.join(dir, "life", "habits.md"), "utf8");
    assert.ok(habitsMd.includes("Meditate"));
    assert.ok(habitsMd.includes("Standup prep"));
  } finally {
    cleanup();
  }
}

// 3. Goals, Focus Sessions, Timers, Memories (with profile.md mirror), Prompt Context & HUD Snapshot
{
  const { vault, lifeOs, dir, cleanup } = makeStore("UTC");
  try {
    const now = new Date("2026-05-10T10:00:00Z");
    const nowMs = now.getTime();

    // Goals
    const g = lifeOs.addGoal({
      title: "Run a half marathon",
      domain: "health",
      progress_pct: 40,
      next_milestone: "10K tempo run",
      now,
    });
    const gUpd = lifeOs.updateGoal(g.id, { progress_pct: 60 }, now);
    assert.equal(gUpd?.progress_pct, 60);
    assert.ok(fs.readFileSync(path.join(dir, "life", "goals.md"), "utf8").includes("Run a half marathon"));

    // Focus sessions
    const foc = lifeOs.startFocus("Architecture review", 1500, nowMs);
    assert.equal(lifeOs.getActiveFocus(nowMs + 1000)?.id, foc.id);
    assert.equal(lifeOs.expireFocusSessions(nowMs + 1000).length, 0);
    const expired = lifeOs.expireFocusSessions(nowMs + 1500 * 1000);
    assert.equal(expired.length, 1);
    assert.equal(expired[0].status, "completed");
    assert.equal(lifeOs.getActiveFocus(nowMs + 1501 * 1000), null);

    // Start another active focus for HUD test
    lifeOs.startFocus("Deep coding", 1500, nowMs);

    // Timers (active + auto-pruning)
    lifeOs.trackTimer({ id: "t_past", label: "Old", duration_sec: 60, fire_at_ms: nowMs - 1000 });
    lifeOs.trackTimer({ id: "t_future", label: "Pasta", duration_sec: 300, fire_at_ms: nowMs + 300_000 });
    const activeTimers = lifeOs.listActiveTimers(nowMs);
    assert.equal(activeTimers.length, 1);
    assert.equal(activeTimers[0].label, "Pasta");

    // Memories + profile.md mirror + dedupe
    const m1 = lifeOs.remember({ category: "preference", content: "Prefers dark roast espresso", now });
    assert.equal(m1.added, true);
    const m1Dup = lifeOs.remember({ category: "preference", content: "prefers dark roast espresso", now });
    assert.equal(m1Dup.added, false);
    assert.equal(lifeOs.memoryCount(), 1);
    assert.ok(vault.getProfile().includes("Prefers dark roast espresso"));

    // Tasks & habits for HUD + prompt context
    lifeOs.addTask({ title: "Review PR #42", priority: "high", now });
    lifeOs.addHabit({ name: "Hydrate", now });

    const ctx = lifeOs.getPromptContext(900, now);
    assert.ok(ctx.includes("Deep coding"));
    assert.ok(ctx.includes("Review PR #42"));
    assert.ok(ctx.includes("Hydrate"));
    assert.ok(ctx.includes("Run a half marathon"));

    const pendingJob: AgentJob = {
      job_id: "job_1",
      prompt: "Deploy gateway",
      worker: "claude",
      status: "awaiting_approval",
      summary: "Needs PIN",
      created_at: now.toISOString(),
      updated_at: now.toISOString(),
    };
    const hud = lifeOs.buildHudSnapshot({ jobs: [pendingJob], now });
    assert.equal(hud.type, "hud_state");
    assert.equal(hud.version, 1);
    assert.equal(hud.greeting, "Good morning");
    assert.equal(hud.open_task_count, 1);
    assert.equal(hud.tasks.length, 1);
    assert.equal(hud.habits.length, 1);
    assert.equal(hud.habits_done_today, 0);
    assert.equal(hud.focus?.label, "Deep coding");
    assert.equal(hud.timers.length, 1);
    assert.equal(hud.pending_approvals, 1);
    assert.equal(hud.memory_count, 1);
    assert.ok(hud.headline.length <= 56);
    assert.equal(hud.insight?.kind, "agent");
  } finally {
    cleanup();
  }
}

// 4. Timezone safety (America/Chicago due-dates + local midnight streak rollover), duplicate safety,
//    atomic Markdown mirrors, weekend weekday-habit suppression, and HUD empty/long-title edge cases
{
  const { vault, lifeOs, dir, cleanup } = makeStore("America/Chicago");
  try {
    // Empty state HUD check
    const emptyNow = new Date("2026-05-10T15:00:00Z"); // 10:00 AM CDT (Sunday)
    const emptyHud = lifeOs.buildHudSnapshot({ now: emptyNow });
    assert.equal(emptyHud.open_task_count, 0);
    assert.equal(emptyHud.tasks.length, 0);
    assert.equal(emptyHud.habits.length, 0);
    assert.equal(emptyHud.focus, null);
    assert.equal(emptyHud.insight, null);
    assert.equal(emptyHud.headline, "All clear — ready when you are");
    assert.equal(emptyHud.briefing_summary, "All clear today.");

    // Date-only ISO strings ("YYYY-MM-DD") in America/Chicago (UTC-5) MUST NOT shift to yesterday!
    const tToday = lifeOs.addTask({ title: "Pay rent", due_at: "2026-05-10", priority: "high", now: emptyNow });
    const tTomorrow = lifeOs.addTask({ title: "Call accountant", due_at: "2026-05-11", now: emptyNow });
    const tYesterday = lifeOs.addTask({ title: "Submit expense report", due_at: "2026-05-09", now: emptyNow });
    const tFourDaysLate = lifeOs.addTask({ title: "Renew domain", due_at: "2026-05-06", now: emptyNow });
    const tFuture = lifeOs.addTask({ title: "Board review", due_at: "2026-05-18", now: emptyNow });
    const longTitle = "A".repeat(140);
    const tLong = lifeOs.addTask({ title: longTitle, project: "P".repeat(40), due_at: "2026-05-10T16:30", now: emptyNow });

    // Open-task deduplication: adding "pay rent" again upgrades/merges without creating a duplicate open row
    const tTodayDup = lifeOs.addTask({ title: "  pay   rent ", project: "home", now: emptyNow });
    assert.equal(tTodayDup.id, tToday.id, "duplicate open task merges idempotently");
    assert.equal(tTodayDup.project, "home");

    const overdue = lifeOs.listOverdueTasks(emptyNow).map((t) => t.id);
    assert.ok(!overdue.includes(tToday.id), "today's YYYY-MM-DD task in America/Chicago must not be overdue");
    assert.ok(!overdue.includes(tTomorrow.id));
    assert.ok(overdue.includes(tYesterday.id));
    assert.ok(overdue.includes(tFourDaysLate.id));

    const snap = lifeOs.buildHudSnapshot({ now: emptyNow });
    const byId = new Map(snap.tasks.map((t) => [t.id, t]));
    assert.equal(byId.get(tToday.id)?.due_label, "Today");
    assert.equal(byId.get(tTomorrow.id)?.due_label, "Tomorrow");
    assert.equal(byId.get(tYesterday.id)?.due_label, "Overdue");
    assert.equal(byId.get(tFourDaysLate.id)?.due_label, "Overdue 4d");
    assert.equal(byId.get(tFuture.id)?.due_label, "May 18");
    assert.equal(byId.get(tLong.id)?.due_label, "4:30pm");
    assert.ok((byId.get(tLong.id)?.title.length ?? 999) <= 80, "long HUD task titles are clipped cleanly");
    assert.ok((byId.get(tLong.id)?.project?.length ?? 999) <= 24, "long HUD project tags are clipped cleanly");

    // Local midnight rollover in America/Chicago:
    // 2026-05-10T04:55:00Z is still Saturday 2026-05-09 23:55 CDT!
    const satLateCdt = new Date("2026-05-10T04:55:00Z");
    // 2026-05-10T05:05:00Z is Sunday 2026-05-10 00:05 CDT!
    const sunJustPastMidnightCdt = new Date("2026-05-10T05:05:00Z");

    const hRun = lifeOs.addHabit({ name: "Run", cadence: "daily", now: satLateCdt });
    // Exact-name habit deduplication: "Crunch" contains "run" as substring, MUST create a distinct habit!
    const hCrunch = lifeOs.addHabit({ name: "Crunch", cadence: "daily", now: satLateCdt });
    assert.notEqual(hCrunch.id, hRun.id, "addHabit must not substring-collide 'Crunch' with 'Run'");

    lifeOs.checkinHabit(hRun.id, satLateCdt);
    assert.equal(lifeOs.findHabit(hRun.id, satLateCdt)?.done_today, true);
    assert.equal(lifeOs.findHabit(hRun.id, satLateCdt)?.streak, 1);

    // 10 minutes later across Chicago midnight: done_today flips false, streak stays 1, next checkin -> 2
    assert.equal(lifeOs.findHabit(hRun.id, sunJustPastMidnightCdt)?.done_today, false);
    assert.equal(lifeOs.findHabit(hRun.id, sunJustPastMidnightCdt)?.streak, 1);
    const sunCheck = lifeOs.checkinHabit(hRun.id, sunJustPastMidnightCdt);
    assert.equal(sunCheck?.habit.streak, 2);

    // Weekday habit with >=3d streak should NOT be flagged at-risk on Sunday
    const hWeekday = lifeOs.addHabit({ name: "Code review", cadence: "weekday", now: new Date("2026-05-06T15:00:00Z") });
    lifeOs.checkinHabit(hWeekday.id, new Date("2026-05-06T15:00:00Z")); // Wed
    lifeOs.checkinHabit(hWeekday.id, new Date("2026-05-07T15:00:00Z")); // Thu
    lifeOs.checkinHabit(hWeekday.id, new Date("2026-05-08T15:00:00Z")); // Fri (streak=3)
    assert.equal(
      lifeOs.habitsAtRisk(emptyNow, 3).some((h) => h.id === hWeekday.id),
      false,
      "weekday habit must not trigger at-risk nudge on Sunday"
    );

    // Starting a new focus session after a previous one already elapsed marks the old row 'completed', not 'cancelled'
    const f1 = lifeOs.startFocus("Block 1", 600, emptyNow.getTime());
    const laterMs = emptyNow.getTime() + 700_000;
    lifeOs.startFocus("Block 2", 600, laterMs);
    const f1Row = vault.db.prepare(`SELECT status FROM life_focus WHERE id = ?`).get(f1.id) as { status: string };
    assert.equal(f1Row.status, "completed");

    // Atomic Markdown mirror left zero temporary files behind
    const lifeFiles = fs.readdirSync(path.join(dir, "life"));
    assert.equal(lifeFiles.some((f) => f.endsWith(".tmp")), false, "no leftover .tmp files in vault/life");
  } finally {
    cleanup();
  }
}

console.log("LIFE OS TEST PASSED");
