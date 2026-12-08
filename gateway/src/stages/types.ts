import type { EdisonEmotion, PersonaChoice, R1Mode, SeeSubMode } from "../../../shared/protocol.js";
import type { SessionTurn } from "../session.js";
import type { ToolContext, ToolRegistry } from "../tools/index.js";
import type { VaultNote } from "../vault.js";

export interface TurnInput {
  mode: R1Mode;
  seeSubMode?: SeeSubMode;
  targetLang?: string;
  persona?: PersonaChoice;
  pcm16Audio?: Buffer;
  sampleRate: number;
  jpegImage?: Buffer;
  recentVisualJpeg?: Buffer;
  textOverride?: string;
  vaultContext: VaultNote[];
  userProfile?: string;
  lifeOsContext?: string;
  history?: SessionTurn[];
  toolRegistry?: ToolRegistry;
  toolContext?: ToolContext;
  whisper?: boolean;
  replyContext?: string;
  /** One prompt line with the user's approximate (city-level) location, or empty. */
  location?: string;
}

export type ReasonInput = TurnInput;

export interface StreamCallbacks {
  onTranscript?: (transcript: string) => void;
  onEmotion?: (emotion: EdisonEmotion) => void;
  onSentence?: (sentence: string) => void;
  isCancelled?: () => boolean;
}

export interface SttResult {
  transcript: string;
}

export interface LlmResult {
  title: string;
  spokenReply: string;
  cardBody: string;
  transcript?: string;
  emotion?: EdisonEmotion;
  saveToVault?: {
    folder: "memos" | "vision" | "memory";
    title: string;
    body: string;
    tags: string[];
  };
  agentTask?: {
    prompt: string;
    worker: string;
  };
}

export interface TtsChunk {
  pcm16: Buffer;
  sampleRate: number;
}

/** Modular stage interface — swap STT, LLM, or TTS independently with zero R1 client changes. */
export interface VoicePipelineProvider {
  readonly name: string;
  transcribe(pcm16Audio: Buffer, sampleRate: number): Promise<SttResult>;
  reason(input: TurnInput, transcript: string): Promise<LlmResult>;
  reasonStream?(input: TurnInput, transcript: string, cb: StreamCallbacks): Promise<LlmResult>;
  synthesize(text: string): AsyncGenerator<TtsChunk, void, void>;
}

/** Wrap raw mono 16-bit PCM into a standard RIFF WAV container for audio-capable LLM/STT APIs. */
export function pcm16ToWav(pcm: Buffer, sampleRate: number): Buffer {
  const numChannels = 1;
  const bitsPerSample = 16;
  const byteRate = (sampleRate * numChannels * bitsPerSample) / 8;
  const blockAlign = (numChannels * bitsPerSample) / 8;
  const header = Buffer.alloc(44);
  header.write("RIFF", 0);
  header.writeUInt32LE(36 + pcm.length, 4);
  header.write("WAVE", 8);
  header.write("fmt ", 12);
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20); // PCM
  header.writeUInt16LE(numChannels, 22);
  header.writeUInt32LE(sampleRate, 24);
  header.writeUInt32LE(byteRate, 28);
  header.writeUInt16LE(blockAlign, 32);
  header.writeUInt16LE(bitsPerSample, 34);
  header.write("data", 36);
  header.writeUInt32LE(pcm.length, 40);
  return Buffer.concat([header, pcm]);
}

/** Generate a short warm two-tone confirmation chime as 24 kHz mono PCM16 (used for offline/mock TTS). */
export function generateWarmChimePcm(sampleRate = 24000, durationMs = 240): Buffer {
  const totalSamples = Math.floor((sampleRate * durationMs) / 1000);
  const buf = Buffer.alloc(totalSamples * 2);
  const half = Math.floor(totalSamples / 2);
  for (let i = 0; i < totalSamples; i++) {
    const freq = i < half ? 523.25 : 659.25; // C5 -> E5 warm interval
    const t = i / sampleRate;
    const localIdx = i < half ? i : i - half;
    const localLen = i < half ? half : totalSamples - half;
    const env = Math.sin((Math.PI * localIdx) / localLen);
    const sample = Math.round(Math.sin(2 * Math.PI * freq * t) * env * 6500);
    buf.writeInt16LE(sample, i * 2);
  }
  return buf;
}
