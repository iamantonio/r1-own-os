import assert from "node:assert/strict";
import { TtsPipeline } from "./tts_pipeline.js";
import type { TtsChunk } from "./stages/types.js";

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const chunk = (s: string): TtsChunk => ({ pcm16: Buffer.from(s), sampleRate: 24000 });

async function run(): Promise<void> {
  // 1. Order is preserved even when later sentences synthesize faster.
  {
    const started: string[] = [];
    const out: string[] = [];
    const synth = async function* (text: string) {
      started.push(text);
      await sleep(text === "one" ? 120 : 10);
      yield chunk(`${text}-a`);
      yield chunk(`${text}-b`);
    };
    const p = new TtsPipeline(synth, (c) => out.push(c.pcm16.toString()), () => false, 2);
    const t0 = Date.now();
    p.enqueue("one");
    p.enqueue("two");
    p.enqueue("three");
    await sleep(5);
    assert.deepEqual(started, ["one", "two"], "two sentences synthesize at once (bounded prefetch)");
    await p.drain();
    assert.deepEqual(out, ["one-a", "one-b", "two-a", "two-b", "three-a", "three-b"]);
    // Sequential would be 120 + 10 + 10 = 140 ms+; prefetch overlaps "two" with "one".
    assert.ok(Date.now() - t0 < 140, `prefetch should overlap synthesis (${Date.now() - t0} ms)`);
    assert.ok(p.firstEmitAt !== null);
  }

  // 2. A failed sentence is skipped; the rest still play.
  {
    const out: string[] = [];
    const errors: string[] = [];
    const synth = async function* (text: string) {
      await sleep(5);
      if (text === "bad") throw new Error("boom");
      yield chunk(text);
    };
    const p = new TtsPipeline(synth, (c) => out.push(c.pcm16.toString()), () => false, 2, (_e, t) => errors.push(t));
    p.enqueue("good1");
    p.enqueue("bad");
    p.enqueue("good2");
    await p.drain();
    assert.deepEqual(out, ["good1", "good2"]);
    assert.deepEqual(errors, ["bad"]);
  }

  // 3. Cancellation stops emitting and drain() still resolves.
  {
    let cancelled = false;
    const out: string[] = [];
    const synth = async function* (text: string) {
      for (let i = 0; i < 5; i++) {
        await sleep(10);
        yield chunk(`${text}${i}`);
      }
    };
    const p = new TtsPipeline(synth, (c) => out.push(c.pcm16.toString()), () => cancelled, 2);
    p.enqueue("x");
    p.enqueue("y");
    await sleep(25);
    cancelled = true;
    await p.drain();
    assert.ok(out.length > 0 && out.length < 10, `stopped early (${out.length} chunks)`);
  }

  console.log("TTS PIPELINE TEST PASSED");
}

run().catch((err) => {
  console.error("TTS PIPELINE TEST FAILED:", err);
  process.exit(1);
});
