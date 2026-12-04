import { WebSocket } from "ws";

/**
 * One ASK turn over the Gemini Live API: the session opens when the user starts
 * talking, their audio streams in as they speak, and the spoken reply streams
 * back as soon as they stop. Measured on the VPS: ~0.6-0.7 s from end of
 * speech to first audio, against 1.7-2.7 s for transcribe -> reason -> TTS.
 *
 * Push-to-talk, so the model's own voice-activity detection is off and the turn
 * is bounded by activityStart / activityEnd.
 */
export const LIVE_URL =
  "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

export interface LiveTurnOptions {
  apiKey: string;
  model: string; // e.g. "gemini-4-live"
  voice: string; // prebuilt voice, e.g. "Kore"
  systemText: string;
  inputSampleRate: number;
  url?: string; // tests point this at a local server
  /** Give up if the session isn't set up within this (ms). */
  setupTimeoutMs?: number;
  /** After end(): give up if the server goes quiet this long (ms). */
  idleTimeoutMs?: number;
  /** Reply audio as it arrives (PCM16 mono). */
  onAudio: (pcm16: Buffer, sampleRate: number) => void;
  /** Transcript of what the model said, accumulated. */
  onReplyText?: (text: string) => void;
  /** Transcript of what the user said, accumulated (also kept for partial replies). */
  onUserText?: (text: string) => void;
}

export interface LiveTurnResult {
  replyText: string;
  userText: string;
  audioSeconds: number;
  gotAudio: boolean;
}

export class GeminiLiveTurn {
  private ws: WebSocket | null = null;
  private ready = false;
  private ended = false;
  private closed = false;
  private readonly pending: Buffer[] = [];
  private replyText = "";
  private userText = "";
  private audioBytesIn = 0;
  private gotAudio = false;
  private timer: NodeJS.Timeout | null = null;
  private resolveDone: ((r: LiveTurnResult) => void) | null = null;
  private rejectDone: ((e: Error) => void) | null = null;
  readonly done: Promise<LiveTurnResult>;

  constructor(private readonly o: LiveTurnOptions) {
    this.done = new Promise((res, rej) => {
      this.resolveDone = res;
      this.rejectDone = rej;
    });
    this.done.catch(() => {}); // callers that never await must not crash the process
  }

  start(): void {
    const ws = new WebSocket(this.o.url || LIVE_URL, {
      headers: { "x-goog-api-key": this.o.apiKey },
      handshakeTimeout: this.o.setupTimeoutMs ?? 5000,
    });
    this.ws = ws;
    // A session that never gets set up must not hold the turn.
    this.arm(this.o.setupTimeoutMs ?? 5000, "live setup timeout");
    ws.on("open", () => {
      ws.send(
        JSON.stringify({
          setup: {
            model: `models/${this.o.model}`,
            generationConfig: {
              responseModalities: ["AUDIO"],
              speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: this.o.voice } } },
            },
            systemInstruction: { parts: [{ text: this.o.systemText }] },
            realtimeInputConfig: { automaticActivityDetection: { disabled: true } },
            inputAudioTranscription: {},
            outputAudioTranscription: {},
          },
        })
      );
    });
    ws.on("message", (raw) => this.onMessage(raw.toString()));
    ws.on("unexpected-response", (_req, res) => this.fail(`live HTTP ${res.statusCode}`));
    ws.on("error", (e) => this.fail(`live error: ${e.message}`));
    ws.on("close", (code, reason) => {
      if (!this.closed) this.fail(`live closed ${code} ${reason.toString().slice(0, 120)}`);
    });
  }

  /** The user's audio (PCM16 mono at inputSampleRate), streamed as it is spoken. */
  pushAudio(pcm16: Buffer): void {
    if (this.closed || this.ended || pcm16.length === 0) return;
    this.audioBytesIn += pcm16.length;
    if (!this.ready) {
      this.pending.push(pcm16);
      return;
    }
    this.sendAudio(pcm16);
  }

  /** The user stopped talking: the model answers now. */
  end(): void {
    if (this.closed || this.ended) return;
    this.ended = true;
    if (this.ready) {
      this.send({ realtimeInput: { activityEnd: {} } });
      this.arm(this.o.idleTimeoutMs ?? 8000, "live reply timeout");
    }
  }

  cancel(): void {
    this.finish(null, new Error("cancelled"));
  }

  private onMessage(text: string): void {
    if (this.closed) return;
    let msg: Record<string, any>;
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (msg.setupComplete) {
      this.ready = true;
      this.clearTimer(); // set up; while the user talks there's no deadline
      this.send({ realtimeInput: { activityStart: {} } });
      for (const b of this.pending.splice(0)) this.sendAudio(b);
      if (this.ended) {
        this.send({ realtimeInput: { activityEnd: {} } });
        this.arm(this.o.idleTimeoutMs ?? 8000, "live reply timeout");
      }
      return;
    }
    // While answering, any message proves the session is alive.
    if (this.ended) this.arm(this.o.idleTimeoutMs ?? 8000, "live reply timeout");
    const sc = msg.serverContent;
    if (!sc) return;
    for (const part of sc.modelTurn?.parts || []) {
      const data = part.inlineData?.data;
      if (!data) continue;
      const rate = Number(/rate=(\d+)/.exec(String(part.inlineData.mimeType || ""))?.[1] || 24000);
      this.gotAudio = true;
      this.o.onAudio(Buffer.from(data, "base64"), rate);
    }
    if (sc.inputTranscription?.text) {
      this.userText += sc.inputTranscription.text;
      this.o.onUserText?.(this.userText);
    }
    if (sc.outputTranscription?.text) {
      this.replyText += sc.outputTranscription.text;
      this.o.onReplyText?.(this.replyText);
    }
    if (sc.turnComplete && this.ended) this.finish(this.result(), null);
  }

  private sendAudio(pcm16: Buffer): void {
    this.send({
      realtimeInput: { audio: { data: pcm16.toString("base64"), mimeType: `audio/pcm;rate=${this.o.inputSampleRate}` } },
    });
  }

  private send(obj: unknown): void {
    const ws = this.ws;
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    try {
      ws.send(JSON.stringify(obj));
    } catch {}
  }

  private result(): LiveTurnResult {
    return {
      replyText: this.replyText.trim(),
      userText: this.userText.trim(),
      audioSeconds: this.audioBytesIn / (2 * Math.max(1, this.o.inputSampleRate)),
      gotAudio: this.gotAudio,
    };
  }

  private arm(ms: number, why: string): void {
    this.clearTimer();
    this.timer = setTimeout(() => this.fail(why), ms);
    this.timer.unref?.();
  }

  private clearTimer(): void {
    if (this.timer) clearTimeout(this.timer);
    this.timer = null;
  }

  private fail(why: string): void {
    this.finish(null, new Error(why));
  }

  private finish(result: LiveTurnResult | null, err: Error | null): void {
    if (this.closed) return;
    this.closed = true;
    this.clearTimer();
    try {
      this.ws?.terminate(); // close() can wait on a dead peer; terminate never does
    } catch {}
    if (err) this.rejectDone?.(err);
    else if (result) this.resolveDone?.(result);
  }
}
