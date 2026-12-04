import assert from "node:assert/strict";
import { GeminiProvider } from "./stages/gemini.js";
import type { TurnInput } from "./stages/types.js";

/**
 * Feeds scripted model output through GeminiProvider.reasonStream (network
 * stubbed) in awkward slices, and checks what would be spoken versus what is
 * parsed as metadata.
 */
class ScriptedGemini extends GeminiProvider {
  constructor(private readonly script: string, private readonly sliceSize: number) {
    super({ apiKey: "test" });
  }
  // Same shape as the real streaming call: chunks with candidates[0].content.parts[].text
  protected async *streamGeminiScripted(): AsyncGenerator<Record<string, unknown>> {
    for (let i = 0; i < this.script.length; i += this.sliceSize) {
      yield { candidates: [{ content: { parts: [{ text: this.script.slice(i, i + this.sliceSize) }] } }] };
    }
  }
}
// streamGemini is private in the provider; patch it on the prototype for the test.
(ScriptedGemini.prototype as unknown as { streamGemini: unknown }).streamGemini = function (this: ScriptedGemini) {
  return (this as unknown as { streamGeminiScripted: () => AsyncGenerator }).streamGeminiScripted();
};

const input: TurnInput = { mode: "ask", sampleRate: 16000, vaultContext: [] };

async function speak(script: string, slice: number) {
  const spoken: string[] = [];
  const transcripts: string[] = [];
  const g = new ScriptedGemini(script, slice);
  const res = await g.reasonStream(input, "", {
    onSentence: (s) => spoken.push(s),
    onTranscript: (t) => transcripts.push(t),
  });
  return { spoken, transcripts, res };
}

async function run(): Promise<void> {
  const replyFirst =
    "EMOTION: happy\nREPLY: Sure, the timer is set for ten minutes. Enjoy your pasta tonight!\n---\nTRANSCRIPT: set a pasta timer\nTITLE: Pasta Timer\n";
  for (const slice of [1, 3, 7, 1000]) {
    const { spoken, transcripts, res } = await speak(replyFirst, slice);
    const all = spoken.join(" ");
    assert.ok(all.includes("timer is set for ten minutes"), `slice ${slice}: reply spoken`);
    assert.ok(!/TRANSCRIPT|TITLE|---|Pasta Timer/.test(all), `slice ${slice}: trailer must not be spoken: ${all}`);
    assert.equal(res.title, "Pasta Timer", `slice ${slice}: title parsed`);
    assert.equal(res.emotion, "happy", `slice ${slice}: emotion parsed`);
    assert.deepEqual(transcripts, ["set a pasta timer"], `slice ${slice}: transcript parsed`);
    assert.ok(!res.spokenReply.includes("TRANSCRIPT"), `slice ${slice}: spokenReply clean`);
  }

  // Older header-first format still works.
  {
    const legacy = "TRANSCRIPT: what's up\nTITLE: Greeting\nEMOTION: curious\nREPLY: Not much, just here to help you out today.\n";
    const { spoken, res } = await speak(legacy, 4);
    assert.ok(spoken.join(" ").includes("just here to help"));
    assert.equal(res.title, "Greeting");
  }

  // A reply that never writes the trailer is spoken in full.
  {
    const { spoken } = await speak("EMOTION: neutral\nREPLY: Here is a longer answer. It has two sentences.", 5);
    assert.ok(spoken.join(" ").includes("It has two sentences."));
  }

  // Prose that merely mentions a title mid-line is still spoken.
  {
    const { spoken } = await speak("REPLY: The book's title: Dune, is a classic. You should read it soon.\n---\nTITLE: Dune\n", 2);
    assert.ok(spoken.join(" ").includes("title: Dune, is a classic"));
  }

  console.log("GEMINI STREAM PARSER TEST PASSED");
}

run().catch((err) => {
  console.error("GEMINI STREAM PARSER TEST FAILED:", err);
  process.exit(1);
});
