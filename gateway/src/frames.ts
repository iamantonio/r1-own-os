/**
 * Binary WebSocket frames between the gateway and the R1. Every frame is
 * [magic u8][payload]; the turn frames carry the turn id in the payload.
 */

/** Gateway -> R1 TTS audio: [idLen u8][turn_id utf8][seq u32 BE][sample_rate u32 BE][pcm16]. */
export const FRAME_TTS_DOWN = 0x54;
/** R1 -> gateway turn audio (once the welcome announces bin_audio): [idLen u8][turn_id utf8][pcm16 16 kHz]. */
export const FRAME_TURN_AUDIO_UP = 0x55;
/** Live call audio, both directions: raw pcm16. */
export const FRAME_CALL_AUDIO = 0x41;
/** Live call video, gateway -> R1: one H.264 access unit. */
export const FRAME_CALL_VIDEO = 0x56;

/** Prefixes the magic byte. */
export function frame(magic: number, payload: Buffer): Buffer {
  const out = Buffer.allocUnsafe(payload.length + 1);
  out[0] = magic;
  payload.copy(out, 1);
  return out;
}

/** The FRAME_TTS_DOWN payload, or null if the turn id is too long for one length byte. */
export function encodeTtsPayload(turnId: string, seq: number, sampleRate: number, pcm16: Buffer): Buffer | null {
  const id = Buffer.from(turnId, "utf8");
  if (id.length > 255) return null;
  const head = Buffer.allocUnsafe(1 + id.length + 8);
  head[0] = id.length;
  id.copy(head, 1);
  head.writeUInt32BE(seq >>> 0, 1 + id.length);
  head.writeUInt32BE(sampleRate >>> 0, 5 + id.length);
  return Buffer.concat([head, pcm16]);
}

/** Splits a whole FRAME_TURN_AUDIO_UP frame (magic included); null if malformed. */
export function decodeTurnAudioFrame(buf: Buffer): { turnId: string; pcm: Buffer } | null {
  if (buf.length <= 2 || buf[0] !== FRAME_TURN_AUDIO_UP) return null;
  const idLen = buf[1];
  if (buf.length <= 2 + idLen) return null;
  return {
    turnId: buf.subarray(2, 2 + idLen).toString("utf8"),
    pcm: Buffer.from(buf.subarray(2 + idLen)),
  };
}
