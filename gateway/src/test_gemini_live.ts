import assert from "node:assert/strict";
import { WebSocketServer } from "ws";
import { GeminiLiveTurn } from "./stages/gemini_live.js";

type Behave = "ok" | "drop" | "reject" | "no_audio" | "drop_after_audio" | "silent" | "no_setup";

async function withServer(behave: Behave, fn: (url: string, log: string[]) => Promise<void>): Promise<void> {
  const wss = new WebSocketServer({
    port: 0,
    host: "127.0.0.1",
    verifyClient: (_info, cb) => (behave === "reject" ? cb(false, 403, "Forbidden") : cb(true)),
  });
  const log: string[] = [];
  wss.on("connection", (ws, req) => {
    log.push(`key:${req.headers["x-goog-api-key"]}`);
    if (behave === "drop") { ws.close(1011, "boom"); return; }
    if (behave === "no_setup") return; // never answers the setup
    ws.on("message", (raw) => {
      const m = JSON.parse(raw.toString());
      if (m.setup) {
        log.push(`setup:${m.setup.model}:${m.setup.realtimeInputConfig.automaticActivityDetection.disabled}`);
        setTimeout(() => ws.send(JSON.stringify({ setupComplete: {} })), 80); // audio arrives before this
      } else if (m.realtimeInput?.activityStart) log.push("start");
      else if (m.realtimeInput?.audio) log.push(`audio:${Buffer.from(m.realtimeInput.audio.data, "base64").length}:${m.realtimeInput.audio.mimeType}`);
      else if (m.realtimeInput?.activityEnd) {
        log.push("end");
        if (behave === "silent") return; // stops answering mid-turn
        if (behave === "no_audio") {
          ws.send(JSON.stringify({ serverContent: { outputTranscription: { text: "hm" }, turnComplete: true } }));
          return;
        }
        if (behave === "drop_after_audio") {
          ws.send(JSON.stringify({ serverContent: { outputTranscription: { text: "Partial" } } }));
          ws.send(JSON.stringify({ serverContent: { modelTurn: { parts: [{ inlineData: { mimeType: "audio/pcm;rate=24000", data: Buffer.alloc(96).toString("base64") } }] } } }));
          setTimeout(() => ws.terminate(), 30);
          return;
        }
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

  const opts = (url: string, extra: Record<string, unknown> = {}) => ({
    apiKey: "k", model: "m", voice: "Kore", systemText: "", inputSampleRate: 16000, url, onAudio: () => {}, ...extra,
  });

  // Cancelled while still setting up: rejects at once, socket closed.
  await withServer("ok", async (url) => {
    const t = new GeminiLiveTurn(opts(url));
    t.start();
    t.cancel();
    await assert.rejects(t.done, /cancelled/);
  });

  // A finished turn with no audio: resolves, gotAudio false (the caller then uses the normal pipeline).
  await withServer("no_audio", async (url) => {
    const t = new GeminiLiveTurn(opts(url));
    t.start();
    t.end();
    const r = await t.done;
    assert.equal(r.gotAudio, false);
  });

  // HTTP error on connect.
  await withServer("reject", async (url) => {
    const t = new GeminiLiveTurn(opts(url));
    t.start();
    await assert.rejects(t.done, /live HTTP 403/);
  });

  // Connection lost after some audio: rejects, but the partial reply text was delivered.
  await withServer("drop_after_audio", async (url) => {
    let audio = 0;
    let reply = "";
    const t = new GeminiLiveTurn(opts(url, { onAudio: () => audio++, onReplyText: (x: string) => (reply = x) }));
    t.start();
    t.end();
    await assert.rejects(t.done, /live closed/);
    assert.equal(audio, 1);
    assert.equal(reply, "Partial");
  });

  // The server goes quiet after the user stops talking: the idle timeout ends the turn.
  await withServer("silent", async (url) => {
    const t = new GeminiLiveTurn(opts(url, { idleTimeoutMs: 200 }));
    t.start();
    await new Promise((r) => setTimeout(r, 120)); // let setup complete
    const started = Date.now();
    t.end();
    await assert.rejects(t.done, /live reply timeout/);
    assert.ok(Date.now() - started < 1000, "gave up promptly");
  });

  // The session never gets set up: the setup timeout ends it.
  await withServer("no_setup", async (url) => {
    const t = new GeminiLiveTurn(opts(url, { setupTimeoutMs: 200 }));
    t.start();
    t.end();
    await assert.rejects(t.done, /live setup timeout/);
  });

  console.log("GEMINI LIVE TURN TEST PASSED");
}

main().catch((err) => {
  console.error("GEMINI LIVE TEST FAILED:", err);
  process.exitCode = 1;
});
