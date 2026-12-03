import type { TtsChunk } from "./types.js";

/**
 * Streaming ElevenLabs TTS adapter (eleven_flash_v2_5, ~75ms TTFB).
 * Requests raw 24 kHz mono 16-bit signed PCM (`output_format=pcm_24000`) so chunks stream
 * directly to the Rabbit R1's AudioTrack with zero transcoding and instant first-word latency.
 */
export class ElevenLabsTts {
  private readonly apiKey: string;
  voiceId: string;
  readonly modelId: string;

  constructor(opts: { apiKey: string; voiceId?: string; modelId?: string }) {
    this.apiKey = opts.apiKey;
    // Default: "George" — override via ELEVENLABS_VOICE_ID
    this.voiceId = opts.voiceId || "JBFqnCBsd6RMkjVDRZzb";
    // Use high-fidelity streaming model (override via ELEVENLABS_MODEL_ID, e.g. eleven_multilingual_v2 or eleven_v4)
    this.modelId = opts.modelId || "eleven_v4_turbo";
  }

  setVoiceId(voiceId: string): void {
    if (voiceId && voiceId.trim()) {
      this.voiceId = voiceId.trim();
    }
  }

  async listVoices(): Promise<Array<{ id: string; name: string; category: string }>> {
    const res = await fetch("https://api.elevenlabs.io/v1/voices", {
      headers: { "xi-api-key": this.apiKey },
    });
    if (!res.ok) throw new Error(`ElevenLabs HTTP ${res.status}`);
    const data = (await res.json()) as {
      voices?: Array<{ voice_id: string; name: string; category?: string }>;
    };
    const raw = data.voices ?? [];
    // Sort user's custom/generated/professional voices first, then premades
    const rank = (cat?: string) =>
      cat === "generated" || cat === "cloned" ? 0 : cat === "professional" ? 1 : 2;
    return raw
      .map((v) => ({
        id: v.voice_id,
        name: v.name.split(" - ")[0].trim() || v.name,
        category: v.category || "premade",
      }))
      .sort((a, b) => rank(a.category) - rank(b.category) || a.name.localeCompare(b.name));
  }

  async *synthesize(text: string): AsyncGenerator<TtsChunk, void, void> {
    if (!text.trim()) return;
    // Omit optimize_streaming_latency=3 and voice_settings overrides so ElevenLabs preserves each
    // voice's exact tuned studio profile (similarity_boost, speed, stability, speaker_boost).
    const url =
      `https://api.elevenlabs.io/v1/text-to-speech/${encodeURIComponent(this.voiceId)}/stream` +
      `?output_format=pcm_24000`;

    const res = await fetch(url, {
      method: "POST",
      headers: {
        "xi-api-key": this.apiKey,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        text,
        model_id: this.modelId,
      }),
    });

    if (!res.ok || !res.body) {
      const err = await res.text().catch(() => "");
      throw new Error(`ElevenLabs HTTP ${res.status}: ${err.slice(0, 240)}`);
    }

    // Stream 24 kHz mono PCM16 in ~150ms aligned frames (7200 bytes; always even for 16-bit samples)
    const FRAME_BYTES = 7200;
    let carry = Buffer.alloc(0);

    const reader = res.body.getReader();
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        if (!value || value.byteLength === 0) continue;
        carry = carry.length > 0 ? Buffer.concat([carry, Buffer.from(value)]) : Buffer.from(value);
        while (carry.length >= FRAME_BYTES) {
          const out = carry.subarray(0, FRAME_BYTES);
          carry = carry.subarray(FRAME_BYTES);
          yield { pcm16: out, sampleRate: 24000 };
        }
      }
      // Flush remaining aligned samples
      const evenLen = carry.length & ~1;
      if (evenLen > 0) {
        yield { pcm16: carry.subarray(0, evenLen), sampleRate: 24000 };
      }
    } finally {
      reader.releaseLock();
    }
  }
}
