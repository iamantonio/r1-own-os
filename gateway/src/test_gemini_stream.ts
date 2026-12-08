import assert from "node:assert/strict";
import { cleanSpokenText, GeminiProvider } from "./stages/gemini.js";
import type { TurnInput } from "./stages/types.js";

/**
 * Feeds scripted model output through GeminiProvider.reasonStream (network
 * stubbed) in awkward slices, and checks what would be spoken versus what is
 * parsed as metadata.
 */
class ScriptedGemini extends GeminiProvider {
  private round = 0;
  /** One entry per model round; a round may end with a tool call. */
  constructor(private readonly rounds: Array<{ text: string; toolCall?: string }>, private readonly sliceSize: number) {
    super({ apiKey: "test" });
  }
  // Same shape as the real streaming call: chunks with candidates[0].content.parts[]
  protected async *streamGeminiScripted(): AsyncGenerator<Record<string, unknown>> {
    const r = this.rounds[Math.min(this.round++, this.rounds.length - 1)];
    for (let i = 0; i < r.text.length; i += this.sliceSize) {
      yield { candidates: [{ content: { parts: [{ text: r.text.slice(i, i + this.sliceSize) }] } }] };
    }
    if (r.toolCall) yield { candidates: [{ content: { parts: [{ functionCall: { name: r.toolCall, args: {} } }] } }] };
  }
}
// streamGemini is private in the provider; patch it on the prototype for the test.
(ScriptedGemini.prototype as unknown as { streamGemini: unknown }).streamGemini = function (this: ScriptedGemini) {
  return (this as unknown as { streamGeminiScripted: () => AsyncGenerator }).streamGeminiScripted();
};

const stubTools = {
  getDeclarations: () => [{ name: "web_search" }],
  execute: async () => ({ ok: true, result: "sunny" }),
};
const input: TurnInput = {
  mode: "ask",
  sampleRate: 16000,
  vaultContext: [],
  toolRegistry: stubTools as unknown as TurnInput["toolRegistry"],
  toolContext: {} as TurnInput["toolContext"],
};

async function speak(script: string | Array<{ text: string; toolCall?: string }>, slice: number) {
  const spoken: string[] = [];
  const transcripts: string[] = [];
  const g = new ScriptedGemini(typeof script === "string" ? [{ text: script }] : script, slice);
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

  // A tool round between two full answers: both replies spoken, no metadata
  // spoken, the post-tool round's title wins.
  for (const slice of [1, 4, 1000]) {
    const { spoken, res } = await speak(
      [
        { text: "EMOTION: neutral\nREPLY: Let me check.\n---\nTRANSCRIPT: weather\nTITLE: Checking\n", toolCall: "web_search" },
        { text: "EMOTION: happy\nREPLY: It is sunny today, enjoy it.\n---\nTITLE: Weather\n" },
      ],
      slice
    );
    const all = spoken.join(" ");
    assert.ok(all.includes("Let me check.") && all.includes("It is sunny today"), `slice ${slice}: both rounds spoken: ${all}`);
    assert.ok(!/EMOTION|REPLY:|TITLE|---/.test(all), `slice ${slice}: no metadata spoken: ${all}`);
    assert.equal(res.title, "Weather");
    assert.ok(/check\.\s+It is sunny/.test(res.spokenReply), `slice ${slice}: rounds separated: ${res.spokenReply}`);
  }

  // A "---" inside the real reply doesn't lose the text after it.
  {
    const { spoken, res } = await speak("REPLY: Here are two options for you.\n---\nOption one is pasta tonight.\n", 3);
    assert.ok(spoken.join(" ").includes("Option one is pasta"), spoken.join(" | "));
    assert.ok(res.cardBody.includes("Option one is pasta") || res.spokenReply.includes("Option one is pasta"));
  }

  // Metadata on the reply's own line is neither spoken nor lost.
  {
    const { spoken, res } = await speak("EMOTION: neutral\nREPLY: Your timer is set right now. --- TRANSCRIPT: set timer TITLE: Timer\n", 2);
    const all = spoken.join(" ");
    assert.ok(all.includes("timer is set") && !/TRANSCRIPT|TITLE|---/.test(all), all);
    assert.equal(res.title, "Timer");
  }

  // Spoken TTS cleanliness: stray Markdown (**bold**, unpaired **, `code`, bullets, headings, links)
  // is stripped from spoken sentences and spokenReply without mangling math or negative numbers.
  {
    assert.equal(
      cleanSpokenText("## Summary\n- [ ] Ship **Jarvis HUD** with `hud_v1` ([spec](https://example.com/spec))"),
      "Summary\nShip Jarvis HUD with hud_v1 (spec)"
    );
    assert.equal(cleanSpokenText("**Unpaired bold across sentence split."), "Unpaired bold across sentence split.");
    assert.equal(cleanSpokenText("Second half of bold.**"), "Second half of bold.");
    assert.equal(cleanSpokenText("2 * 3 = 6 and it is -5 degrees for a 25-minute walk."), "2 * 3 = 6 and it is -5 degrees for a 25-minute walk.");
    assert.equal(cleanSpokenText("---"), "");

    const mdScript =
      "EMOTION: focused\nREPLY: **Top priority:** run `npm test` now.\n- First, check the gateway logs.\n- [ ] Verify **zero** errors!\n---\nTRANSCRIPT: status check\nTITLE: Status Check\n";
    for (const slice of [2, 5, 1000]) {
      const { spoken, res } = await speak(mdScript, slice);
      const joined = spoken.join(" ");
      assert.ok(!joined.includes("**") && !joined.includes("`"), `slice ${slice}: no markdown in spoken: ${joined}`);
      assert.ok(!res.spokenReply.includes("**") && !res.spokenReply.includes("`"), `slice ${slice}: clean spokenReply`);
      assert.ok(joined.includes("Top priority: run npm test now."), `slice ${slice}: preserved spoken words: ${joined}`);
      assert.ok(joined.includes("First, check the gateway logs."), `slice ${slice}: stripped bullet prefix: ${joined}`);
      assert.ok(joined.includes("Verify zero errors!"), `slice ${slice}: stripped checkbox & bold: ${joined}`);
    }
  }

  console.log("GEMINI STREAM PARSER TEST PASSED");
}

run().catch((err) => {
  console.error("GEMINI STREAM PARSER TEST FAILED:", err);
  process.exit(1);
});
