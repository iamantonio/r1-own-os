import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { classifyAutoRoute, pickThinkingCue } from "./reflex_router.js";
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

  // Timers / volume -> local_fast
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Set a 5 minute timer for pasta" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Cancel timer" }), "local_fast");
  assert.equal(classifyAutoRoute({ ...autoOnline, transcript: "Turn down the volume" }), "local_fast");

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

  console.log("REFLEX ROUTER TEST PASSED");
}

run().catch((err) => {
  console.error("REFLEX ROUTER TEST FAILED:", err);
  process.exit(1);
});
