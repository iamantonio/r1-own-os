import {
  generateWarmChimePcm,
  type LlmResult,
  type SttResult,
  type TtsChunk,
  type TurnInput,
  type VoicePipelineProvider,
} from "./types.js";

/**
 * Deterministic local pipeline used when GEMINI_API_KEY is unset.
 * Lets you verify full R1 PTT audio, Camera2 JPEG upload, Markdown/SQLite vault writes,
 * Mac bridge job dispatch, and PCM16 audio playback before adding an API key.
 */
export class MockLocalProvider implements VoicePipelineProvider {
  readonly name = "mock-local (set GEMINI_API_KEY in gateway/.env for Gemini)";

  async transcribe(pcm16Audio: Buffer, sampleRate: number): Promise<SttResult> {
    const seconds = (pcm16Audio.length / 2 / Math.max(sampleRate, 1)).toFixed(1);
    return {
      transcript: `[local test audio: ${seconds}s, ${pcm16Audio.length} bytes PCM16 @ ${sampleRate}Hz]`,
    };
  }

  async reason(input: TurnInput, transcript: string): Promise<LlmResult> {
    const prompt = input.textOverride?.trim() || transcript || "Empty turn";
    const imgInfo = input.jpegImage ? ` + image (${(input.jpegImage.length / 1024).toFixed(1)} KB JPEG)` : "";

    if (input.mode === "memo") {
      return {
        title: "Memo Saved",
        spokenReply: "Memo captured and indexed in your Markdown vault.",
        cardBody: `${prompt}${imgInfo}\n\nSaved locally to your Markdown vault. Set GEMINI_API_KEY to enable full Gemini transcription & tagging.`,
        saveToVault: {
          folder: "memos",
          title: prompt.slice(0, 48) || "Voice Memo",
          body: `${prompt}${imgInfo}`,
          tags: ["memo", "voice"],
        },
      };
    }

    if (input.mode === "see") {
      return {
        title: "Vision Capture",
        spokenReply: input.jpegImage
          ? "Camera frame received and saved to your vision vault."
          : "No camera frame arrived yet; check See mode.",
        cardBody: `Captured frame${imgInfo}.\nPrompt: ${prompt}\n\nSet GEMINI_API_KEY in gateway/.env for live Gemini vision analysis & OCR.`,
        saveToVault: input.jpegImage
          ? {
              folder: "vision",
              title: "R1 Camera Capture",
              body: `Prompt: ${prompt}\nFrame size: ${input.jpegImage.length} bytes.`,
              tags: ["vision", "camera"],
            }
          : undefined,
      };
    }

    if (input.mode === "interp") {
      const lang = input.targetLang || "Spanish";
      return {
        title: `TRANS · ${lang.toUpperCase()}`,
        spokenReply: `[${lang} translation] ${prompt}`,
        cardBody: `[${lang}] ${prompt}`,
      };
    }

    if (input.mode === "agents") {
      return {
        title: "Agent Task Queued",
        spokenReply: "Task queued for your Mac bridge daemon.",
        cardBody: `Queued job:\n${prompt}`,
        agentTask: {
          prompt,
          worker: "default",
        },
      };
    }

    const hits = input.vaultContext.length
      ? `\n\nVault context (${input.vaultContext.length}): ${input.vaultContext[0].title}`
      : "";
    return {
      title: "Gateway Online (Local Mode)",
      spokenReply: "Gateway received your audio over WebSocket. Add GEMINI_API_KEY to enable live Gemini answers.",
      cardBody: `Heard: ${prompt}${imgInfo}${hits}\n\nAdd GEMINI_API_KEY in gateway/.env to enable Gemini Flash & TTS.`,
    };
  }

  async *synthesize(_text: string): AsyncGenerator<TtsChunk, void, void> {
    const pcm = generateWarmChimePcm(24000, 260);
    const half = Math.floor(pcm.length / 2) & ~1;
    yield { pcm16: pcm.subarray(0, half), sampleRate: 24000 };
    yield { pcm16: pcm.subarray(half), sampleRate: 24000 };
  }
}
