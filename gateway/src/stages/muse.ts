import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import readline from "node:readline";
import { childEnv } from "../child_env.js";
import { guardChild } from "../proc_guard.js";

export interface MusePairCallbacks {
  onReady: (bleName: string) => void;
  onTx: (hex: string) => void;
  onDisconnect: (delay: number) => void;
  onPaired: (username: string, bleName: string) => void;
  onError: (err: string) => void;
}

export interface MuseRuntimeHooks {
  onCommandInvoke?: (name: string, params: Record<string, unknown>) => Promise<Record<string, unknown>>;
  onProactiveMessage?: (msg: { id: string; museName: string; reply: string; speak?: boolean; title?: string; spoken?: string }) => void;
  onStatusChange?: (connected: boolean, paired: boolean, museName: string) => void;
  onUnpaired?: (reason: string) => void;
  onOptionPrompt?: (prompt: {
    prompt_id: string;
    message_id: string;
    widget_id: string;
    question: string;
    options: string[];
    state_version?: number;
  }) => void;
  onAvatarUpdated?: (info: { etag: string; bg_hex?: string; has_pixel?: boolean }) => void;
  onChatHistory?: (messages: Array<{ id: string; role: string; text: string; created_at?: string }>) => void;
  onSideChatChanged?: (sessionId: string | null) => void;
}

export interface MuseAskResult {
  reply: string;
  museName: string;
  delivered: boolean;
  pending?: boolean;
  reason?: string;
  lastStatus?: string;
  /** What a pending Muse approval is for. Only the Muse phone app can answer it. */
  approval?: MuseApprovalDetails;
}

export interface MuseApprovalDetails {
  title: string;
  spoken: string;
  card: string;
}

function parseApproval(raw: unknown): MuseApprovalDetails | undefined {
  if (!raw || typeof raw !== "object") return undefined;
  const a = raw as Record<string, unknown>;
  const str = (v: unknown, max: number) => (typeof v === "string" ? v.slice(0, max) : "");
  const details = { title: str(a.title, 120), spoken: str(a.spoken, 600), card: str(a.card, 800) };
  return details.spoken && details.card ? details : undefined;
}

export interface MuseAskOptions {
  requestId?: string;
  wavAudio?: Buffer;
  outputModality?: "text" | "voice";
  sessionId?: string;
  onStatus?: (label: string, code?: string) => void;
  onDelta?: (delta: string, fullText: string, messageId: string) => void;
  onTtsMp3Chunk?: (chunk: Buffer, isFinal: boolean, ok: boolean) => void;
}

export function pcm16ToWav(pcm16: Buffer, sampleRate = 16000, channels = 1): Buffer {
  const header = Buffer.alloc(44);
  const byteRate = sampleRate * channels * 2;
  const blockAlign = channels * 2;
  header.write("RIFF", 0, "ascii");
  header.writeUInt32LE(36 + pcm16.length, 4);
  header.write("WAVE", 8, "ascii");
  header.write("fmt ", 12, "ascii");
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20); // PCM
  header.writeUInt16LE(channels, 22);
  header.writeUInt32LE(sampleRate, 24);
  header.writeUInt32LE(byteRate, 28);
  header.writeUInt16LE(blockAlign, 32);
  header.writeUInt16LE(16, 34); // bits per sample
  header.write("data", 36, "ascii");
  header.writeUInt32LE(pcm16.length, 40);
  return Buffer.concat([header, pcm16]);
}

/**
 * Streaming MP3 -> 24 kHz mono PCM16LE decoder using ffmpeg on stdin/stdout.
 * Degrades cleanly if ffmpeg is unavailable so callers can fall back to text TTS.
 */
export class Mp3ToPcm24kDecoder {
  private proc: ChildProcessWithoutNullStreams | null = null;
  private carry: Buffer = Buffer.alloc(0);
  private closed = false;
  private readonly onPcm: (pcm: Buffer) => void;
  private readonly donePromise: Promise<boolean>;
  private resolveDone!: (producedAudio: boolean) => void;
  private producedAudio = false;

  constructor(onPcm: (pcm: Buffer) => void) {
    this.onPcm = onPcm;
    this.donePromise = new Promise((resolve) => {
      this.resolveDone = resolve;
    });
    try {
      const p = spawn("ffmpeg", [
        "-hide_banner",
        "-loglevel", "error",
        "-f", "mp3",
        "-i", "pipe:0",
        "-f", "s16le",
        "-ar", "24000",
        "-ac", "1",
        "pipe:1",
      ]);
      this.proc = p;
      const FRAME_BYTES = 7200; // 150 ms @ 24 kHz mono PCM16
      p.stdout.on("data", (d: Buffer) => {
        if (this.closed || !d.length) return;
        this.carry = this.carry.length ? Buffer.concat([this.carry, d]) : d;
        while (this.carry.length >= FRAME_BYTES) {
          const out = this.carry.subarray(0, FRAME_BYTES);
          this.carry = this.carry.subarray(FRAME_BYTES);
          this.producedAudio = true;
          this.onPcm(out);
        }
      });
      p.on("error", () => {
        this.proc = null;
        this.finish();
      });
      p.on("close", () => {
        if (!this.closed) {
          const evenLen = this.carry.length & ~1;
          if (evenLen > 0) {
            this.producedAudio = true;
            this.onPcm(this.carry.subarray(0, evenLen));
          }
          this.carry = Buffer.alloc(0);
        }
        this.proc = null;
        this.finish();
      });
      p.stdin.on("error", () => {});
    } catch {
      this.proc = null;
      this.finish();
    }
  }

  write(mp3Chunk: Buffer): void {
    if (this.closed || !this.proc || !mp3Chunk.length) return;
    try {
      this.proc.stdin.write(mp3Chunk);
    } catch {}
  }

  end(): void {
    if (!this.proc) {
      this.finish();
      return;
    }
    try {
      this.proc.stdin.end();
    } catch {
      this.finish();
    }
  }

  cancel(): void {
    this.closed = true;
    if (this.proc) {
      try { this.proc.kill("SIGKILL"); } catch {}
      this.proc = null;
    }
    this.finish();
  }

  waitDone(): Promise<boolean> {
    return this.donePromise;
  }

  private finish(): void {
    this.resolveDone(this.producedAudio);
  }
}

export class MuseRequestError extends Error {
  readonly delivered: boolean;
  readonly cancelled: boolean;

  constructor(message: string, opts?: { delivered?: boolean; cancelled?: boolean }) {
    super(message);
    this.name = "MuseRequestError";
    this.delivered = Boolean(opts?.delivered);
    this.cancelled = Boolean(opts?.cancelled);
  }
}

interface PendingMuseRequest {
  resolve: (v: MuseAskResult) => void;
  reject: (e: MuseRequestError) => void;
  onStatus?: (label: string, code?: string) => void;
  onDelta?: (delta: string, fullText: string, messageId: string) => void;
  onTtsMp3Chunk?: (chunk: Buffer, isFinal: boolean, ok: boolean) => void;
}

const OUTER_REQUEST_TIMEOUT_MS = 105_000;

/**
 * Manages Meta Muse pairing (`muse_pair_worker.py`) and live Noise/WebSocket chat (`muse_chat_worker.py`)
 * using Meta's official Apache-2.0 `musegadget` Python SDK.
 */
export class MuseBridgeManager {
  private readonly pythonBin: string;
  private readonly stateDir: string;
  private readonly stagesDir: string;
  private hooks: MuseRuntimeHooks = {};

  private pairProc: ChildProcessWithoutNullStreams | null = null;
  private chatProc: ChildProcessWithoutNullStreams | null = null;
  private pending = new Map<string, PendingMuseRequest>();

  connected = false;
  museName = "Muse";
  registeredSkills: string[] = [];
  activeSessionId: string | null = null;
  avatarEtag: string | null = null;
  avatarBgHex: string | null = null;

  constructor(opts: { pythonBin: string; stateDir: string; stagesDir: string }) {
    this.pythonBin = opts.pythonBin;
    this.stateDir = opts.stateDir;
    this.stagesDir = opts.stagesDir;
  }

  setRuntimeHooks(hooks: MuseRuntimeHooks): void {
    this.hooks = hooks;
  }

  isPaired(): boolean {
    return fs.existsSync(path.join(this.stateDir, "pairing.json"));
  }

  hasSdkToken(): boolean {
    return fs.existsSync(path.join(this.stateDir, "sdk_token"));
  }

  startChatWorker(): void {
    if (!fs.existsSync(this.pythonBin)) return;
    if (this.chatProc) return;
    const script = path.join(this.stagesDir, "muse_chat_worker.py");
    if (!fs.existsSync(script)) return;

    const proc = spawn(this.pythonBin, [script], {
      env: childEnv(["MUSE_", "MUSEGADGET_"], { MUSEGADGET_STATE_DIR: this.stateDir }),
      stdio: ["pipe", "pipe", "pipe"],
    });
    guardChild(proc, "muse_chat_worker");
    this.chatProc = proc;

    const rl = readline.createInterface({ input: proc.stdout });
    rl.on("line", (line) => {
      try {
        const msg = JSON.parse(line) as Record<string, unknown>;
        if (msg.event === "status") {
          const prevConnected = this.connected;
          const prevName = this.museName;
          this.connected = Boolean(msg.connected);
          if (typeof msg.muse_name === "string" && msg.muse_name) this.museName = msg.muse_name;
          if (Array.isArray(msg.skills)) this.registeredSkills = msg.skills.map(String);
          const paired = msg.paired !== undefined ? Boolean(msg.paired) : this.isPaired();
          if (prevConnected !== this.connected || prevName !== this.museName) {
            this.hooks.onStatusChange?.(this.connected, paired, this.museName);
          }
          return;
        }
        if (msg.event === "unpaired") {
          this.connected = false;
          this.hooks.onUnpaired?.(String(msg.reason || "unpaired"));
          this.hooks.onStatusChange?.(false, false, this.museName);
          return;
        }
        if (msg.event === "turn_status") {
          const id = typeof msg.id === "string" ? msg.id : "";
          const p = id ? this.pending.get(id) : undefined;
          const label = typeof msg.label === "string" ? msg.label : "";
          const code = typeof msg.code === "string" ? msg.code : "";
          if (p && label) {
            p.onStatus?.(label, code);
          }
          return;
        }
        if (msg.event === "turn_delta") {
          const id = typeof msg.id === "string" ? msg.id : "";
          const p = id ? this.pending.get(id) : undefined;
          const delta = typeof msg.delta === "string" ? msg.delta : "";
          const fullText = typeof msg.text === "string" ? msg.text : "";
          const messageId = typeof msg.message_id === "string" ? msg.message_id : "";
          if (p && (delta || fullText)) {
            p.onDelta?.(delta, fullText, messageId);
          }
          return;
        }
        if (msg.event === "tts_mp3_chunk") {
          const id = typeof msg.id === "string" ? msg.id : "";
          const p = id ? this.pending.get(id) : undefined;
          if (p?.onTtsMp3Chunk) {
            const b64 = typeof msg.b64 === "string" ? msg.b64 : "";
            const chunk = b64 ? Buffer.from(b64, "base64") : Buffer.alloc(0);
            p.onTtsMp3Chunk(chunk, Boolean(msg.final), msg.ok !== false);
          }
          return;
        }
        if (msg.event === "proactive") {
          this.hooks.onProactiveMessage?.({
            id: String(msg.id || crypto.randomBytes(4).toString("hex")),
            museName: String(msg.muse_name || this.museName),
            reply: String(msg.reply || ""),
            speak: Boolean(msg.speak),
            title: typeof msg.title === "string" ? msg.title.slice(0, 80) : undefined,
            spoken: typeof msg.spoken === "string" ? msg.spoken.slice(0, 600) : undefined,
          });
          return;
        }
        if (msg.event === "option_widget") {
          const opts = Array.isArray(msg.options) ? msg.options.map(String) : [];
          if (opts.length > 0) {
            this.hooks.onOptionPrompt?.({
              prompt_id: String(msg.prompt_id || `opt_${crypto.randomBytes(4).toString("hex")}`),
              message_id: String(msg.message_id || ""),
              widget_id: String(msg.widget_id || ""),
              question: String(msg.question || "Choose an option"),
              options: opts,
              state_version: typeof msg.state_version === "number" ? msg.state_version : 0,
            });
          }
          return;
        }
        if (msg.event === "avatar_updated") {
          const etag = String(msg.etag || "");
          const bgHex = typeof msg.bg_hex === "string" && msg.bg_hex ? msg.bg_hex : undefined;
          this.avatarEtag = etag || this.avatarEtag;
          this.avatarBgHex = bgHex ?? this.avatarBgHex;
          this.hooks.onAvatarUpdated?.({ etag, bg_hex: bgHex, has_pixel: Boolean(msg.has_pixel) });
          return;
        }
        if (msg.event === "chat_history" && Array.isArray(msg.messages)) {
          this.hooks.onChatHistory?.(
            msg.messages.map((m: Record<string, unknown>) => ({
              id: String(m.id || ""),
              role: String(m.role || "assistant"),
              text: String(m.text || ""),
              created_at: typeof m.created_at === "string" ? m.created_at : undefined,
            }))
          );
          return;
        }
        if (msg.event === "side_chat_changed") {
          this.activeSessionId = typeof msg.session_id === "string" && msg.session_id ? msg.session_id : null;
          this.hooks.onSideChatChanged?.(this.activeSessionId);
          return;
        }
        if (msg.event === "cmd_invoke") {
          const rpcId = String(msg.rpc_id || "");
          const name = String(msg.name || "");
          const params = (msg.params && typeof msg.params === "object" ? msg.params : {}) as Record<string, unknown>;
          void Promise.resolve(
            this.hooks.onCommandInvoke
              ? this.hooks.onCommandInvoke(name, params)
              : { ok: false, error: { code: "unsupported", message: "No handler configured" } }
          )
            .catch((err) => ({ ok: false, error: { code: "failed", message: (err as Error).message } }))
            .then((result) => {
              try {
                proc.stdin.write(JSON.stringify({ cmd: "cmd_result", rpc_id: rpcId, result }) + "\n");
              } catch {}
            });
          return;
        }
        const id = typeof msg.id === "string" ? msg.id : "";
        const p = id ? this.pending.get(id) : undefined;
        if (p) {
          this.pending.delete(id);
          if (msg.ok) {
            p.resolve({
              reply: String(msg.reply || ""),
              museName: String(msg.muse_name || this.museName),
              delivered: msg.delivered !== undefined ? Boolean(msg.delivered) : true,
              pending: Boolean(msg.pending),
              reason: typeof msg.reason === "string" ? msg.reason : undefined,
              lastStatus: typeof msg.last_status === "string" ? msg.last_status : undefined,
              approval: parseApproval(msg.approval),
            });
          } else {
            p.reject(
              new MuseRequestError(String(msg.error || "Muse error"), {
                delivered: Boolean(msg.delivered),
                cancelled: Boolean(msg.cancelled),
              })
            );
          }
        }
      } catch {}
    });

    proc.stderr.on("data", (d: Buffer) => {
      console.error(d.toString("utf8").trim());
    });

    proc.on("exit", () => {
      this.chatProc = null;
      this.connected = false;
      for (const [, p] of this.pending) {
        p.reject(new MuseRequestError("Muse worker restarted", { delivered: false }));
      }
      this.pending.clear();
      // Auto-restart after 3s if paired
      setTimeout(() => {
        if (this.isPaired()) this.startChatWorker();
      }, 3000);
    });
  }

  cancelRequest(requestId: string): void {
    if (!this.chatProc || !requestId) return;
    try {
      this.chatProc.stdin.write(JSON.stringify({ cmd: "cancel", id: requestId }) + "\n");
    } catch {}
  }

  selectOption(params: {
    widget_id: string;
    message_id: string;
    option_index: number;
    option_text: string;
    state_version?: number;
  }): void {
    if (!this.chatProc) return;
    try {
      this.chatProc.stdin.write(JSON.stringify({ cmd: "option_select", ...params }) + "\n");
    } catch {}
  }

  setSideChat(sessionId: string | null): void {
    this.activeSessionId = sessionId && sessionId.trim() ? sessionId.trim() : null;
    if (!this.chatProc) return;
    try {
      this.chatProc.stdin.write(JSON.stringify({ cmd: "side_chat", session_id: this.activeSessionId }) + "\n");
    } catch {}
  }

  syncChatHistory(limit = 6): void {
    if (!this.chatProc) return;
    try {
      this.chatProc.stdin.write(JSON.stringify({ cmd: "chat_history", limit }) + "\n");
    } catch {}
  }

  refreshAvatar(force = true): void {
    if (!this.chatProc) return;
    try {
      this.chatProc.stdin.write(JSON.stringify({ cmd: "avatar_sync", force }) + "\n");
    } catch {}
  }

  async askMuse(text: string, jpegImage?: Buffer, opts?: MuseAskOptions): Promise<MuseAskResult> {
    if (!this.isPaired()) {
      throw new MuseRequestError("Muse is not paired yet (open 05 SYS -> PAIR MUSE)", { delivered: false });
    }
    if (!this.chatProc) this.startChatWorker();
    const proc = this.chatProc;
    if (!proc) throw new MuseRequestError("Muse Python runtime unavailable", { delivered: false });

    const id = opts?.requestId || `m_${crypto.randomBytes(5).toString("hex")}`;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        this.cancelRequest(id);
        // Treat outer timeout as potentially delivered so the gateway does not contradict Muse via Gemini.
        reject(new MuseRequestError("Muse reply timed out", { delivered: true }));
      }, OUTER_REQUEST_TIMEOUT_MS);
      this.pending.set(id, {
        resolve: (v) => {
          clearTimeout(timer);
          resolve(v);
        },
        reject: (e) => {
          clearTimeout(timer);
          reject(e);
        },
        onStatus: opts?.onStatus,
        onDelta: opts?.onDelta,
        onTtsMp3Chunk: opts?.onTtsMp3Chunk,
      });
      const payload: Record<string, unknown> = { id, text };
      if (jpegImage && jpegImage.length > 0) {
        payload.jpeg_b64 = jpegImage.toString("base64");
      }
      if (opts?.wavAudio && opts.wavAudio.length > 0) {
        payload.wav_b64 = opts.wavAudio.toString("base64");
      }
      if (opts?.outputModality) {
        payload.output_modality = opts.outputModality;
      }
      if (opts?.sessionId) {
        payload.session_id = opts.sessionId;
      }
      proc.stdin.write(JSON.stringify(payload) + "\n");
    });
  }

  // ---- On-demand BLE pairing bridge ----------------------------------------

  startPairing(cb: MusePairCallbacks): void {
    this.stopPairing();
    if (!fs.existsSync(this.pythonBin)) {
      cb.onError("muse_python_missing");
      return;
    }
    const script = path.join(this.stagesDir, "muse_pair_worker.py");
    const proc = spawn(this.pythonBin, [script], {
      env: childEnv(["MUSE_", "MUSEGADGET_"], { MUSEGADGET_STATE_DIR: this.stateDir }),
      stdio: ["pipe", "pipe", "pipe"],
    });
    guardChild(proc, "muse_pair_worker");
    this.pairProc = proc;

    const rl = readline.createInterface({ input: proc.stdout });
    rl.on("line", (line) => {
      try {
        const msg = JSON.parse(line) as Record<string, unknown>;
        if (msg.event === "ready") cb.onReady(String(msg.ble_name || ""));
        else if (msg.event === "tx") cb.onTx(String(msg.hex || ""));
        else if (msg.event === "disconnect") cb.onDisconnect(Number(msg.delay || 0.3));
        else if (msg.event === "paired") {
          cb.onPaired(String(msg.username || ""), String(msg.ble_name || ""));
          // Immediately start live Muse chat worker!
          this.startChatWorker();
        } else if (msg.event === "error") {
          cb.onError(String(msg.error || "pairing_error"));
        }
      } catch {}
    });

    proc.stderr.on("data", (d: Buffer) => {
      console.error(d.toString("utf8").trim());
    });

    proc.on("exit", () => {
      if (this.pairProc === proc) this.pairProc = null;
    });
  }

  feedBleRx(hex: string): void {
    this.pairProc?.stdin.write(JSON.stringify({ cmd: "rx", hex }) + "\n");
  }

  feedBleMtu(mtu: number): void {
    this.pairProc?.stdin.write(JSON.stringify({ cmd: "mtu", mtu }) + "\n");
  }

  feedBleDisconnect(): void {
    this.pairProc?.stdin.write(JSON.stringify({ cmd: "disconnect" }) + "\n");
  }

  stopPairing(): void {
    if (this.pairProc) {
      try {
        this.pairProc.stdin.write(JSON.stringify({ cmd: "stop" }) + "\n");
      } catch {}
      try {
        this.pairProc.kill();
      } catch {}
      this.pairProc = null;
    }
  }

  createCallManager(): MuseCallManager {
    return new MuseCallManager(this.pythonBin, this.stagesDir, this.stateDir);
  }
}

export interface MuseCallCallbacks {
  onState: (state: "connecting" | "active" | "working" | "ended" | "error", mode: "voice" | "video", reason?: string, error?: string) => void;
  onAudioDown: (pcm24k: Buffer) => void;
  onVideoUnit: (h264AnnexB: Buffer, width: number, height: number) => void;
  onCaption: (ev: { response_id?: string; delta?: string; text?: string; final?: boolean }) => void;
  onFlush: () => void;
}

/**
 * Manages an on-demand Muse Realtime VoiceCall / VideoCall worker (`muse_call_worker.py`)
 * running on a separate voice-only Noise LinkSession (`register_device=False`).
 */
export class MuseCallManager {
  private proc: ChildProcessWithoutNullStreams | null = null;
  private active = false;
  private mode: "voice" | "video" = "voice";

  constructor(
    private readonly pythonBin: string,
    private readonly stagesDir: string,
    private readonly stateDir: string
  ) {}

  isActive(): boolean {
    return this.active && this.proc !== null;
  }

  getMode(): "voice" | "video" {
    return this.mode;
  }

  start(
    mode: "voice" | "video",
    opts: { fullDuplex?: boolean; threadId?: string },
    cb: MuseCallCallbacks
  ): void {
    this.hangup();
    if (!fs.existsSync(this.pythonBin)) {
      cb.onState("error", mode, undefined, "muse_python_missing");
      return;
    }
    this.mode = mode;
    this.active = true;
    const script = path.join(this.stagesDir, "muse_call_worker.py");
    const proc = spawn(this.pythonBin, [script], {
      env: childEnv(["MUSE_", "MUSEGADGET_"], { MUSEGADGET_STATE_DIR: this.stateDir }),
      stdio: ["pipe", "pipe", "pipe"],
    });
    guardChild(proc, "muse_call_worker");
    this.proc = proc;
    // After a restart the old worker keeps talking for a moment (its "ended"
    // state, its exit). Those must not touch the new call's state or fire the
    // old callbacks, which used to end the call that had just started.
    const isCurrent = () => this.proc === proc;

    const rl = readline.createInterface({ input: proc.stdout });
    rl.on("line", (line) => {
      if (!isCurrent()) return;
      try {
        const msg = JSON.parse(line) as Record<string, unknown>;
        const ev = String(msg.event || "");
        if (ev === "call_state") {
          const st = String(msg.state || "ended") as "connecting" | "active" | "working" | "ended" | "error";
          const m = (msg.mode === "video" ? "video" : "voice") as "voice" | "video";
          if (st === "ended" || st === "error") this.active = false;
          cb.onState(
            st,
            m,
            typeof msg.reason === "string" ? msg.reason : undefined,
            typeof msg.error === "string" ? msg.error : undefined
          );
        } else if (ev === "audio_down" && typeof msg.pcm_b64 === "string") {
          cb.onAudioDown(Buffer.from(msg.pcm_b64, "base64"));
        } else if (ev === "video_unit" && typeof msg.h264_b64 === "string") {
          cb.onVideoUnit(
            Buffer.from(msg.h264_b64, "base64"),
            Number(msg.width || 0),
            Number(msg.height || 0)
          );
        } else if (ev === "caption") {
          cb.onCaption({
            response_id: typeof msg.response_id === "string" ? msg.response_id : undefined,
            delta: typeof msg.delta === "string" ? msg.delta : undefined,
            text: typeof msg.text === "string" ? msg.text : undefined,
            final: Boolean(msg.final),
          });
        } else if (ev === "playback_flushed") {
          cb.onFlush();
        }
      } catch {}
    });

    proc.stderr.on("data", (d: Buffer) => {
      const s = d.toString("utf8").trim();
      if (s) console.error(s);
    });

    proc.on("exit", () => {
      if (!isCurrent()) return; // replaced or hung up: not this call's business anymore
      const wasActive = this.active;
      this.proc = null;
      this.active = false;
      if (wasActive) {
        cb.onState("ended", this.mode, "worker_exit");
      }
    });

    proc.stdin.write(
      JSON.stringify({
        cmd: "start",
        mode,
        full_duplex: Boolean(opts.fullDuplex),
        thread_id: opts.threadId || undefined,
      }) + "\n"
    );
  }

  pushAudio(pcm24k: Buffer): void {
    if (!this.proc || !this.active || pcm24k.length === 0) return;
    try {
      this.proc.stdin.write(
        JSON.stringify({ cmd: "audio", pcm_b64: pcm24k.toString("base64") }) + "\n"
      );
    } catch {}
  }

  bargeIn(): void {
    if (!this.proc || !this.active) return;
    try {
      this.proc.stdin.write(JSON.stringify({ cmd: "barge_in" }) + "\n");
    } catch {}
  }

  setHold(held: boolean): void {
    if (!this.proc || !this.active) return;
    try {
      this.proc.stdin.write(JSON.stringify({ cmd: "hold", held }) + "\n");
    } catch {}
  }

  hangup(): void {
    this.active = false;
    const p = this.proc;
    this.proc = null;
    if (p) {
      try {
        p.stdin.write(JSON.stringify({ cmd: "hangup" }) + "\n");
      } catch {}
      setTimeout(() => {
        try {
          if (!p.killed) p.kill();
        } catch {}
      }, 1500);
    }
  }
}
