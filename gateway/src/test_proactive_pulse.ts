import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { HudInsight } from "../../shared/protocol.js";
import { buildPersonalBriefing } from "./briefing.js";
import { LifeOsStore } from "./life_os.js";
import { isQuietHours, ProactivePulseScheduler, type PulsePushPayload } from "./proactive_pulse.js";
import { VaultStore } from "./vault.js";

async function run(): Promise<void> {
  // 1. Quiet hours check (22:30 - 07:00 local)
  assert.equal(isQuietHours(new Date("2026-05-10T22:29:00Z"), "UTC"), false);
  assert.equal(isQuietHours(new Date("2026-05-10T22:30:00Z"), "UTC"), true);
  assert.equal(isQuietHours(new Date("2026-05-11T03:00:00Z"), "UTC"), true);
  assert.equal(isQuietHours(new Date("2026-05-11T06:59:00Z"), "UTC"), true);
  assert.equal(isQuietHours(new Date("2026-05-11T07:00:00Z"), "UTC"), false);

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-pulse-"));
  const vault = new VaultStore(dir);
  const lifeOs = new LifeOsStore(vault, "UTC");

  try {
    let clock = new Date("2026-05-10T08:00:00Z");
    const pushes: PulsePushPayload[] = [];
    const hudUpdates: Array<HudInsight | null> = [];
    let digestCalls = 0;

    // Seed a high-priority task and a 3-day habit streak (completed May 7, 8, 9 -> at risk on May 10)
    lifeOs.addTask({ title: "Finish Jarvis gateway", priority: "high", now: new Date("2026-05-09T12:00:00Z") });
    const h = lifeOs.addHabit({ name: "Read 20m", cadence: "daily", now: new Date("2026-05-07T09:00:00Z") });
    lifeOs.checkinHabit(h.id, new Date("2026-05-07T09:00:00Z"));
    lifeOs.checkinHabit(h.id, new Date("2026-05-08T09:00:00Z"));
    lifeOs.checkinHabit(h.id, new Date("2026-05-09T09:00:00Z"));

    const scheduler = new ProactivePulseScheduler({
      lifeOs,
      timeZone: "UTC",
      sourceName: "Jarvis",
      buildBriefing: (reason, now) =>
        buildPersonalBriefing({
          vault,
          lifeOs,
          museName: "Jarvis",
          museConnected: true,
          macBridgeOnline: true,
          timeZone: "UTC",
          reason,
          now,
        }),
      generateDailyDigest: async () => {
        digestCalls++;
      },
      onPush: (p) => pushes.push(p),
      onHudUpdate: (ins) => hudUpdates.push(ins),
      nowFn: () => clock,
    });

    // 2. Morning Brief (08:00) fires once and deduplicates on second tick
    const rMorning1 = await scheduler.tick();
    assert.deepEqual(rMorning1.pushed, ["morning_brief"]);
    assert.equal(pushes.length, 1);
    assert.equal(pushes[0].title, "MORNING BRIEF");

    clock = new Date("2026-05-10T08:15:00Z");
    const rMorning2 = await scheduler.tick();
    assert.deepEqual(rMorning2.pushed, [], "morning brief deduplicated for the day");
    assert.equal(pushes.length, 1);

    // 3. Afternoon Focus Check (14:00) fires when high-pri task is open and no focus active
    clock = new Date("2026-05-10T14:00:00Z");
    const rAfternoon = await scheduler.tick();
    assert.deepEqual(rAfternoon.pushed, ["afternoon_focus"]);
    assert.equal(pushes.length, 2);
    assert.equal(pushes[1].title, "AFTERNOON FOCUS");

    // 4. Expired focus session pushes completion
    lifeOs.startFocus("Gateway refactor", 1500, new Date("2026-05-10T15:00:00Z").getTime());
    clock = new Date("2026-05-10T15:30:00Z");
    const rFocusDone = await scheduler.tick();
    assert.deepEqual(rFocusDone.pushed, ["focus_complete"]);
    assert.equal(pushes.length, 3);
    assert.equal(pushes[2].title, "FOCUS COMPLETE");

    // 5. Streak Nudge (18:30) protects >=3d streak and deduplicates within 4h
    clock = new Date("2026-05-10T18:30:00Z");
    const rStreak1 = await scheduler.tick();
    assert.deepEqual(rStreak1.pushed, ["streak_nudge"]);
    assert.equal(pushes.length, 4);
    assert.ok(pushes[3].body.includes("Read 20m"));

    clock = new Date("2026-05-10T19:30:00Z");
    const rStreak2 = await scheduler.tick();
    assert.deepEqual(rStreak2.pushed, [], "streak nudge deduplicated within 4h");

    // 6. Evening Reflection + Digest (21:15) runs daily digest & pushes once
    clock = new Date("2026-05-10T21:15:00Z");
    const rEvening = await scheduler.tick();
    assert.deepEqual(rEvening.pushed, ["evening_reflection"]);
    assert.equal(digestCalls, 1);
    assert.equal(pushes.length, 5);
    assert.equal(pushes[4].title, "EVENING REFLECTION");

    // 7. Quiet hours (23:00): suppresses pushes/speech even if focus expires, but still updates HUD silently
    const hudBefore = hudUpdates.length;
    lifeOs.startFocus("Late reading", 600, new Date("2026-05-10T22:45:00Z").getTime());
    clock = new Date("2026-05-10T23:00:00Z");
    const rQuiet = await scheduler.tick();
    assert.equal(rQuiet.quiet, true);
    assert.deepEqual(rQuiet.pushed, []);
    assert.equal(pushes.length, 5, "no push during quiet hours");
    assert.ok(hudUpdates.length > hudBefore, "HUD still updated silently during quiet hours");

    // 8. Clean start()/stop() lifecycle + persistent deduplication across simulated gateway restart!
    assert.equal(scheduler.isRunning(), false);
    scheduler.start();
    assert.equal(scheduler.isRunning(), true);
    scheduler.stop();
    assert.equal(scheduler.isRunning(), false);

    // Instantiate a brand-new ProactivePulseScheduler against the same SQLite-backed LifeOsStore
    const restartPushes: PulsePushPayload[] = [];
    const schedulerAfterRestart = new ProactivePulseScheduler({
      lifeOs,
      timeZone: "UTC",
      sourceName: "Jarvis",
      buildBriefing: (reason, now) =>
        buildPersonalBriefing({
          vault,
          lifeOs,
          museName: "Jarvis",
          museConnected: true,
          macBridgeOnline: true,
          timeZone: "UTC",
          reason,
          now,
        }),
      onPush: (p) => restartPushes.push(p),
      onHudUpdate: () => {},
      nowFn: () => clock,
    });
    assert.ok(schedulerAfterRestart.getLatestInsight() !== null, "latestInsight restored across restart");

    // Re-ticking on the same day across morning, afternoon, streak (within 4h), and evening windows MUST NOT re-fire!
    assert.deepEqual((await schedulerAfterRestart.tick(new Date("2026-05-10T08:45:00Z"))).pushed, []);
    assert.deepEqual((await schedulerAfterRestart.tick(new Date("2026-05-10T14:20:00Z"))).pushed, []);
    assert.deepEqual((await schedulerAfterRestart.tick(new Date("2026-05-10T19:45:00Z"))).pushed, []);
    assert.deepEqual((await schedulerAfterRestart.tick(new Date("2026-05-10T21:45:00Z"))).pushed, []);
    assert.equal(restartPushes.length, 0, "zero duplicate pushes after gateway restart on the same day");
    schedulerAfterRestart.stop();
  } finally {
    try {
      vault.db.close();
    } catch {}
    fs.rmSync(dir, { recursive: true, force: true });
  }

  console.log("PROACTIVE PULSE TEST PASSED");
}

run().catch((err) => {
  console.error("PROACTIVE PULSE TEST FAILED:", err);
  process.exit(1);
});
