import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { WebSocket } from "ws";
import { FRAME_TTS_DOWN, FRAME_TURN_AUDIO_UP, decodeTurnAudioFrame, encodeTtsPayload, frame } from "./frames.js";
import { PushQueue, inferProactiveTitle, type QueuedProactivePush } from "./push_queue.js";

type FakeSocket = WebSocket & { acks: boolean; readyState: number };
const sock = (acks: boolean): FakeSocket => ({ acks, readyState: WebSocket.OPEN }) as unknown as FakeSocket;

const dir = fs.mkdtempSync(path.join(os.tmpdir(), "r1-pushq-"));
const file = path.join(dir, "pending.json");
let device: FakeSocket | null = null;
const sent: string[] = [];
const make = () =>
  new PushQueue({
    file,
    device: () => device,
    confirms: (ws) => (ws as FakeSocket).acks,
    send: (item: QueuedProactivePush) => sent.push(item.id),
  });
const push = (id: string) => ({ id, source: "Test", title: id, body: `body ${id}`, emotion: "neutral" as const });

try {
  // Offline: queued and persisted, survives a restart.
  let q = make();
  assert.equal(q.deliverOrQueue(push("a")), false);
  assert.equal(q.deliverOrQueue(push("b")), false);
  assert.equal(q.size, 2);
  q = make();
  assert.equal(q.size, 2, "queue reloads from disk");

  // An ack-capable device: flush sends both, they stay until confirmed.
  const s1 = sock(true);
  device = s1;
  q.flush(s1);
  assert.deepEqual(sent, ["a", "b"]);
  assert.equal(q.size, 2);
  q.flush(s1);
  assert.deepEqual(sent, ["a", "b"], "in-flight pushes are not resent to the same socket");
  q.confirm("a");
  assert.equal(q.size, 1);

  // The socket dies (half-open) and a new one connects: the unconfirmed push goes out again.
  const s2 = sock(true);
  device = s2;
  q.release(s1);
  assert.deepEqual(sent, ["a", "b", "b"]);
  q.confirm("b");
  assert.equal(q.size, 0);

  // Live delivery to an ack-capable socket is tracked until confirmed.
  assert.equal(q.deliverOrQueue(push("c")), true);
  assert.equal(q.size, 1);
  q.confirm("c");
  assert.equal(q.size, 0);

  // An older build (no push_ack): fire and forget.
  const old = sock(false);
  device = null;
  q.deliverOrQueue(push("d"));
  device = old;
  q.flush(old);
  assert.equal(sent.at(-1), "d");
  assert.equal(q.size, 0, "no ack expected, nothing kept");

  // Not the current socket, or closed: nothing is flushed.
  device = null;
  q.deliverOrQueue(push("e"));
  const stale = sock(true);
  q.flush(stale);
  assert.equal(sent.at(-1), "d");
  assert.equal(JSON.parse(fs.readFileSync(file, "utf8")).length, 1);

  assert.equal(inferProactiveTitle("Hermes", "## Morning plan\nstuff"), "Morning plan");
  assert.equal(inferProactiveTitle("Hermes", "Your daily briefing is ready"), "Hermes Briefing");
  assert.equal(inferProactiveTitle("Hermes", "plain text"), "Hermes Update");

  // Frames.
  const pcm = Buffer.from([1, 2, 3, 4]);
  const tts = encodeTtsPayload("turn-1", 7, 24000, pcm)!;
  assert.equal(tts[0], 6);
  assert.equal(tts.subarray(1, 7).toString(), "turn-1");
  assert.equal(tts.readUInt32BE(7), 7);
  assert.equal(tts.readUInt32BE(11), 24000);
  assert.deepEqual(tts.subarray(15), pcm);
  assert.equal(frame(FRAME_TTS_DOWN, tts)[0], FRAME_TTS_DOWN);
  assert.equal(encodeTtsPayload("x".repeat(256), 0, 16000, pcm), null);
  const up = frame(FRAME_TURN_AUDIO_UP, Buffer.concat([Buffer.from([2]), Buffer.from("t9"), pcm]));
  assert.deepEqual(decodeTurnAudioFrame(up), { turnId: "t9", pcm });
  assert.equal(decodeTurnAudioFrame(Buffer.from([FRAME_TURN_AUDIO_UP, 5, 1])), null, "truncated id");
  assert.equal(decodeTurnAudioFrame(Buffer.from([0x41, 1, 2, 3])), null, "other frame");

  console.log("PUSH QUEUE + FRAMES TEST PASSED");
} catch (err) {
  console.error("PUSH QUEUE TEST FAILED:", err);
  process.exitCode = 1;
} finally {
  fs.rmSync(dir, { recursive: true, force: true });
}
