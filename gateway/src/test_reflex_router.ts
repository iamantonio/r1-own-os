import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { classifyAutoRoute, matchInstantReflex, pickThinkingCue, VISION_TRIGGER_RE } from "./reflex_router.js";
import { buildPersonalBriefing } from "./briefing.js";
import { LifeOsStore } from "./life_os.js";
import { VaultStore } from "./vault.js";
import { MuseCommandGuard } from "./tools/muse_guard.js";
import { TtsPipeline, type TtsPipelineChunk } from "./tts_pipeline.js";
import type { TtsChunk } from "./stages/types.js";

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const chunk = (s: string): TtsChunk => ({ pcm16: Buffer.from(s), sampleRate: 24000 });

async function run(): Promise<void> {
  // 1. classifyAutoRoute
  const autoOnline = {
    mode: "ask" as const,
    activeEngine: "auto" as const,
    musePaired: true,
    museConnected: true,
    hasImage: false,
  };

  // Timers / volume -> local_fast (while stock/liquid "volume" stays muse_deep)
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Set a 5 minute timer for pasta" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Set a 90-second timer" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Cancel timer" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Turn down the volume" }), "local_fast");
  assert.equal(
    classifyAutoRoute({ ...autoOnline, transcript: "What is the trading volume on NVDA today?" }),
    "muse_deep"
  );

  // Vault & groceries -> local_fast
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Add oat milk to my grocery list" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Search my vault for Tokyo" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Save this note about the motor" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Give me my daily digest" }), "local_fast");

  // Mac agents -> local_fast
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Run tests on my mac" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Ask Claude Code to refactor the router" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Check git status in my repo" }), "local_fast");

  // Simple time/date -> local_fast
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "What time is it?" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "What's today's date?" }), "local_fast");

  // Deep / cloud queries -> muse_deep
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Check my recent Amazon orders" }), "muse_deep");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Summarize my unread emails from today" }), "muse_deep");
  assert.equal(classifyAutoRoute({ ...autoOnline, mode: "see", hasImage: true, transcript: "What plant is this?" }), "muse_deep");

  // Engine overrides & offline/non-ask modes
  assert.equal(
    classifyAutoRoute({ ...autoOnline, activeEngine: "edison", transcript: "Set a 5 minute timer" }),
    "muse_deep"
  );
  assert.equal(
    classifyAutoRoute({ ...autoOnline, activeEngine: "gemini", transcript: "Summarize my unread emails" }),
    "local_fast"
  );
  assert.equal(
    classifyAutoRoute({ ...autoOnline, activeEngine: "live", transcript: "Summarize my unread emails" }),
    "local_fast"
  );
  assert.equal(
    classifyAutoRoute({ ...autoOnline, museConnected: false, transcript: "Summarize my unread emails" }),
    "local_fast"
  );
  assert.equal(
    classifyAutoRoute({ ...autoOnline, musePaired: false, activeEngine: "edison", transcript: "Hello" }),
    "local_fast"
  );
  assert.equal(
    classifyAutoRoute({ ...autoOnline, mode: "memo", transcript: "Summarize my unread emails" }),
    "local_fast"
  );

  // 2. pickThinkingCue
  const cue1 = pickThinkingCue("Check my unread emails");
  const cue1Again = pickThinkingCue("Check my unread emails");
  assert.equal(cue1, cue1Again, "pickThinkingCue must be deterministic");
  const samples = [
    "Check my unread emails",
    "Track my package",
    "Plan a weekend trip to Kyoto",
    "Find flights to Austin",
    "What is the latest score?",
    "Draft a reply to Alex",
  ];
  const uniqueCues = new Set<string>();
  for (const s of samples) {
    const c = pickThinkingCue(s, "Edison");
    const words = c.trim().split(/\s+/);
    assert.ok(words.length >= 2 && words.length <= 7, `cue must be <= 7 words: "${c}"`);
    uniqueCues.add(c);
  }
  assert.ok(uniqueCues.size >= 2, "pickThinkingCue should vary across transcripts");

  // 3. MuseCommandGuard.evaluate("r1.camera_gaze", ...)
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-guard-gaze-"));
  try {
    const guard = new MuseCommandGuard(path.join(tmpDir, "guard-ledger.jsonl"));
    const parkByPreset = guard.evaluate("r1.camera_gaze", { preset: "park" });
    assert.equal(parkByPreset.action, "allow");
    assert.equal(parkByPreset.requirePin, false);

    const parkByAngle = guard.evaluate("r1.camera_gaze", { angle: 90 });
    assert.equal(parkByAngle.action, "allow");
    assert.equal(parkByAngle.requirePin, false);

    const frontConfirm = guard.evaluate("r1.camera_gaze", { preset: "front" });
    assert.equal(frontConfirm.action, "confirm");
    assert.equal(frontConfirm.requirePin, false);

    const angleConfirm = guard.evaluate("r1.camera_gaze", { angle: 28 });
    assert.equal(angleConfirm.action, "confirm");
    assert.equal(angleConfirm.requirePin, false);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }

  // 4. TtsPipeline sentenceIndex / sentenceText propagation
  {
    const emitted: TtsPipelineChunk[] = [];
    const synth = async function* (text: string) {
      await sleep(text === "First sentence." ? 25 : 5);
      yield chunk(`${text}:1`);
      yield chunk(`${text}:2`);
    };
    const pipe = new TtsPipeline(synth, (c) => emitted.push(c), () => false, 2);
    pipe.enqueue("  First sentence.  ");
    pipe.enqueue("Second sentence.");
    pipe.enqueue("Third sentence.");
    await pipe.drain();

    assert.equal(emitted.length, 6);
    assert.deepEqual(
      emitted.map((c) => [c.sentenceIndex, c.sentenceText, c.pcm16.toString()]),
      [
        [0, "First sentence.", "First sentence.:1"],
        [0, "First sentence.", "First sentence.:2"],
        [1, "Second sentence.", "Second sentence.:1"],
        [1, "Second sentence.", "Second sentence.:2"],
        [2, "Third sentence.", "Third sentence.:1"],
        [2, "Third sentence.", "Third sentence.:2"],
      ]
    );
  }

  // 5. Life-OS local route patterns + VISION_TRIGGER_RE precision + matchInstantReflex (<100ms local reflexes)
  {
    assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Start a 25 minute focus on coding" }), "local_fast");
    assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Start a 15-minute focus on design" }), "local_fast");
    assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Give me my briefing" }), "local_fast");
    assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Add review PR to my tasks" }), "local_fast");
    assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Add buy milk to my list" }), "local_fast");
    assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Track daily meditation habit" }), "local_fast");

    // VISION_TRIGGER_RE: genuine visual requests fire camera
    assert.equal(VISION_TRIGGER_RE.test("Look at this"), true);
    assert.equal(VISION_TRIGGER_RE.test("Look at this receipt"), true);
    assert.equal(VISION_TRIGGER_RE.test("Can you look at this math problem?"), true);
    assert.equal(VISION_TRIGGER_RE.test("What am I looking at?"), true);
    assert.equal(VISION_TRIGGER_RE.test("What is this plant?"), true);
    assert.equal(VISION_TRIGGER_RE.test("What's this?"), true);
    assert.equal(VISION_TRIGGER_RE.test("Read this"), true);
    assert.equal(VISION_TRIGGER_RE.test("Can you read this label for me?"), true);
    assert.equal(VISION_TRIGGER_RE.test("Scan this QR code"), true);

    // VISION_TRIGGER_RE: non-visual / vault / past-tense / digital phrases MUST NOT fire camera
    assert.equal(VISION_TRIGGER_RE.test("Set a 5 minute timer"), false);
    assert.equal(VISION_TRIGGER_RE.test("Read this article I saved"), false);
    assert.equal(VISION_TRIGGER_RE.test("Read this note in my vault"), false);
    assert.equal(VISION_TRIGGER_RE.test("Read this email from Alex"), false);
    assert.equal(VISION_TRIGGER_RE.test("Read this back to me"), false);
    assert.equal(VISION_TRIGGER_RE.test("Read this aloud"), false);
    assert.equal(VISION_TRIGGER_RE.test("I read this book yesterday, recommend another"), false);
    assert.equal(VISION_TRIGGER_RE.test("Have you read this paper on transformers?"), false);
    assert.equal(VISION_TRIGGER_RE.test("Look at this repo on my Mac"), false);
    assert.equal(VISION_TRIGGER_RE.test("Look at this link https://example.com"), false);
    assert.equal(VISION_TRIGGER_RE.test("If you look at this historically, why did Rome fall?"), false);
    assert.equal(VISION_TRIGGER_RE.test("What is this error in my logs?"), false);
    assert.equal(VISION_TRIGGER_RE.test("What is this word in Spanish?"), false);
    assert.equal(VISION_TRIGGER_RE.test("What is this supposed to mean?"), false);
    assert.equal(VISION_TRIGGER_RE.test("Scan this network for open ports"), false);

    const lifeDir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-reflex-life-"));
    const vault = new VaultStore(lifeDir);
    const lifeOs = new LifeOsStore(vault, "UTC");
    try {
      const now = new Date("2026-05-10T14:30:00Z");
      const timersSet: Array<{ id: string; label: string; secs: number }> = [];
      const timersCancelled: Array<string | undefined> = [];
      const ctx = {
        timeZone: "UTC",
        now,
        lifeOs,
        telemetry: { battery_pct: 84, charging: true, wifi_rssi: -52, screen_on: true },
        macBridgeOnline: true,
        setTimer: (label: string, secs: number) => {
          const id = `tmr_${timersSet.length + 1}`;
          timersSet.push({ id, label, secs });
          return { id, label, duration_sec: secs, fire_at_ms: now.getTime() + secs * 1000 };
        },
        cancelTimer: (id?: string) => {
          timersCancelled.push(id);
          return { cancelled: true };
        },
        buildBriefing: (reason?: "manual" | "morning" | "catchup") =>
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
      };

      const rTime = matchInstantReflex("What time is it?", ctx);
      assert.equal(rTime?.kind, "time");
      assert.ok(rTime?.spokenReply.includes("2:30"));
      assert.equal(matchInstantReflex("Hey Jarvis, what time is it please?", ctx)?.kind, "time");

      const rDate = matchInstantReflex("What's today's date?", ctx);
      assert.equal(rDate?.kind, "date");
      assert.ok(rDate?.spokenReply.includes("May 10"));

      const rStatus = matchInstantReflex("What's my battery level?", ctx);
      assert.equal(rStatus?.kind, "status");
      assert.ok(rStatus?.spokenReply.includes("84%"));
      assert.ok(rStatus?.spokenReply.includes("online"));

      // Timers: pasta timer, 90 second timer, hyphenated 90-second timer, compound 1m 30s & 1h 30m timers
      const rTimer = matchInstantReflex("Set a 5 minute pasta timer", ctx);
      assert.equal(rTimer?.kind, "timer");
      assert.equal(rTimer?.hudMutated, true);
      assert.equal(timersSet.length, 1);
      assert.equal(timersSet[0].secs, 300);

      const rTimer90 = matchInstantReflex("set a 90 second timer", ctx);
      assert.equal(rTimer90?.kind, "timer");
      assert.equal(timersSet[1].secs, 90);
      assert.equal(rTimer90?.spokenReply, "Timer set for 90 seconds.");

      const rTimerHyphen = matchInstantReflex("Hey Jarvis, set a 90-second timer", ctx);
      assert.equal(rTimerHyphen?.kind, "timer");
      assert.equal(timersSet[2].secs, 90);

      const rTimerCompound = matchInstantReflex("Set a 1 hour and 30 minute timer", ctx);
      assert.equal(rTimerCompound?.kind, "timer");
      assert.equal(timersSet[3].secs, 5400);
      assert.equal(timersSet[3].label, "Timer");

      // Tasks: "add ... to my tasks", "add buy milk to my list", "complete buy milk", "mark ... as done"
      const rTaskAdd = matchInstantReflex("Add book flights to my tasks", ctx);
      assert.equal(rTaskAdd?.kind, "task");
      const rMilkAdd = matchInstantReflex("add buy milk to my list", ctx);
      assert.equal(rMilkAdd?.kind, "task");
      assert.equal(lifeOs.listTasks({ status: "open" }).length, 2);

      // Named vault checklists ("grocery list") must NOT be hijacked into Life-OS tasks
      assert.equal(matchInstantReflex("add oat milk to my grocery list", ctx), null);

      const rTaskDone = matchInstantReflex("Complete book flights", ctx);
      assert.equal(rTaskDone?.kind, "task");
      const rMilkDone = matchInstantReflex("complete buy milk", ctx);
      assert.equal(rMilkDone?.kind, "task");
      assert.equal(lifeOs.listTasks({ status: "open" }).length, 0);

      lifeOs.addTask({ title: "Design", now });
      lifeOs.addTask({ title: "Pack charger", now });
      const rMarkDone = matchInstantReflex("Mark pack charger as done", ctx);
      assert.equal(rMarkDone?.kind, "task");
      assert.equal(lifeOs.listTasks({ status: "open" }).length, 1);

      // Habits: track habit + check in
      const rHabitTrack = matchInstantReflex("Track daily Workout habit", ctx);
      assert.equal(rHabitTrack?.kind, "habit");
      const rHabit = matchInstantReflex("Check in Workout", ctx);
      assert.equal(rHabit?.kind, "habit");
      assert.ok(rHabit?.spokenReply.includes("1-day streak"));

      lifeOs.addHabit({ name: "Run", now });
      lifeOs.addHabit({ name: "Read", now });

      // Focus: "start a 15 minute focus on design", "start focus for 20 minutes", and scoped stop_focus
      const rFocus15 = matchInstantReflex("start a 15 minute focus on design", ctx);
      assert.equal(rFocus15?.kind, "focus");
      assert.equal(lifeOs.getActiveFocus(now.getTime())?.label, "design");
      assert.equal(lifeOs.getActiveFocus(now.getTime())?.duration_sec, 900);

      const rFocusFor = matchInstantReflex("Start focus for 20 minutes", ctx);
      assert.equal(rFocusFor?.kind, "focus");
      assert.equal(lifeOs.getActiveFocus(now.getTime())?.label, "Deep Focus");
      assert.equal(lifeOs.getActiveFocus(now.getTime())?.duration_sec, 1200);

      const rFocusStop = matchInstantReflex("Stop focus", ctx);
      assert.equal(rFocusStop?.kind, "focus");
      assert.equal(lifeOs.getActiveFocus(now.getTime()), null);
      assert.ok(timersCancelled.length >= 1 && timersCancelled.every((id) => typeof id === "string"));
      // Unrelated pasta timer is still active!
      assert.ok(lifeOs.listActiveTimers(now.getTime()).some((t) => t.label === "pasta"));

      const rBrief = matchInstantReflex("Give me my briefing", ctx);
      assert.equal(rBrief?.kind, "briefing");
      assert.ok(rBrief?.spokenReply.length && rBrief.spokenReply.length <= 220);

      // Conversational & multi-intent utterances MUST return null so LLM handles them (zero false hijacks!)
      const conversationalPrompts = [
        "Explain quantum entanglement simply",
        "Do you have time to help me debug a task?",
        "What time is it in Tokyo right now?",
        "Why does my phone battery drain faster in cold weather?",
        "How should I structure my focus blocks when working from home?",
        "Can you remind me what we talked about yesterday?",
        "Remind me in 10 minutes if it starts raining",
        "Finish this sentence for me: Design is how it works",
        "Complete my thought about system design and architecture",
        "Check in on my Mac agent job that's running",
        "Check in with Sarah about our reading club",
        "Check in for my flight to Austin",
        "Set a 5 minute timer and add garlic bread to my list",
      ];
      for (const prompt of conversationalPrompts) {
        assert.equal(
          matchInstantReflex(prompt, ctx),
          null,
          `expected conversational prompt to bypass reflex router: "${prompt}"`
        );
      }
      // Verify "Design" task and "Run"/"Read" habits were NOT falsely mutated by conversational prompts!
      assert.equal(lifeOs.findTask("Design")?.status, "open");
      assert.equal(lifeOs.findHabit("Run", now)?.done_today, false);
      assert.equal(lifeOs.findHabit("Read", now)?.done_today, false);
    } finally {
      try {
        vault.db.close();
      } catch {}
      fs.rmSync(lifeDir, { recursive: true, force: true });
    }
  }

  console.log("REFLEX ROUTER TEST PASSED");
}

run().catch((err) => {
  console.error("REFLEX ROUTER TEST FAILED:", err);
  process.exit(1);
});
