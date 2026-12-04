import assert from "node:assert/strict";
import { WebSocketServer } from "ws";
import { GeminiLiveTurn } from "./stages/gemini_live.js";

async function withServer(behave: "ok" | "drop", fn: (url: string, log: string[]) => Promise<void>): Promise<void> {
  const wss = new WebSocketServer({ port: 0, host: "127.0.0.1" });
  const log: string[] = [];
  wss.on("connection", (ws, req) => {
    log.push(`key:${req.headers["x-goog-api-key"]}`);
    if (behave === "drop") { ws.close(1011, "boom"); return; }
    ws.on("message", (raw) => {
      const m = JSON.parse(raw.toString());
      if (m.setup) {
        log.push(`setup:${m.setup.model}:${m.setup.realtimeInputConfig.automaticActivityDetection.disabled}`);
        setTimeout(() => ws.send(JSON.stringify({ setupComplete: {} })), 80); // audio arrives before this
      } else if (m.realtimeInput?.activityStart) log.push("start");
      else if (m.realtimeInput?.audio) log.push(`audio:${Buffer.from(m.realtimeInput.audio.data, "base64").length}:${m.realtimeInput.audio.mimeType}`);
      else if (m.realtimeInput?.activityEnd) {
        log.push("end");
        ws.send(JSON.stringify({ serverContent: { inputTranscription: { text: "what is two plus two" } } }));
        ws.send(JSON.stringify({ serverContent: { modelTurn: { parts: [{ inlineData: { mimeType: "audio/pcm;rate=24000", data: Buffer.alloc(480).toString("base64") } }] } } }));
        ws.send(JSON.stringify({ serverContent: { outputTranscription: { text: "Two plus two " } } }));
        ws.send(JSON.stringify({ serverContent: { outputTranscription: { text: "is four." }, turnComplete: true } }));
      }
    });
  });
  await new Promise<void>((r) => wss.on("listening", () => r()));
  const port = (wss.address() as { port: number }).port;
  try { await fn(`ws://127.0.0.1:${port}`, log); } finally { wss.close(); }
}

async function main(): Promise<void> {
  await withServer("ok", async (url, log) => {
    const audio: Array<[number, number]> = [];
    const t = new GeminiLiveTurn({ apiKey: "k1", model: "gemini-4-live", voice: "Kore", systemText: "be brief", inputSampleRate: 16000, url,
      onAudio: (pcm, rate) => audio.push([pcm.length, rate]) });
    t.start();
    t.pushAudio(Buffer.alloc(3200)); // before setupComplete: buffered
    t.pushAudio(Buffer.alloc(3200));
    await new Promise((r) => setTimeout(r, 150));
    t.pushAudio(Buffer.alloc(1600)); // after: sent at once
    t.end();
    const r = await t.done;
    assert.deepEqual(log, ["key:k1", "setup:models/gemini-4-live:true", "start", "audio:3200:audio/pcm;rate=16000",
      "audio:3200:audio/pcm;rate=16000", "audio:1600:audio/pcm;rate=16000", "end"]);
    assert.deepEqual(audio, [[480, 24000]]);
    assert.equal(r.replyText, "Two plus two is four.");
    assert.equal(r.userText, "what is two plus two");
    assert.equal(r.gotAudio, true);
    assert.equal(r.audioSeconds, 8000 / 32000);
  });

  await withServer("ok", async (url, log) => {
    // The user releases before the session is even set up: end is sent after the buffered audio.
    const t = new GeminiLiveTurn({ apiKey: "k", model: "m", voice: "Kore", systemText: "", inputSampleRate: 16000, url, onAudio: () => {} });
    t.start();
    t.pushAudio(Buffer.alloc(640));
    t.end();
    await t.done;
    assert.deepEqual(log.slice(2), ["start", "audio:640:audio/pcm;rate=16000", "end"]);
  });

  await withServer("drop", async (url) => {
    const t = new GeminiLiveTurn({ apiKey: "k", model: "m", voice: "Kore", systemText: "", inputSampleRate: 16000, url, onAudio: () => {} });
    t.start();
    t.end();
    await assert.rejects(t.done, /live closed 1011/);
  });

  console.log("GEMINI LIVE TURN TEST PASSED");
}

main().catch((err) => {
  console.error("GEMINI LIVE TEST FAILED:", err);
  process.exitCode = 1;
});
