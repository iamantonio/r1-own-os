import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { WebSocketServer, WebSocket } from "ws";
import type {
  AgentJob,
  BridgeToGatewayMsg,
  DeviceToGatewayMsg,
  EdisonEmotion,
  EngineChoice,
  GatewayToBridgeMsg,
  GatewayToDeviceMsg,
  OfflineCaptureRequest,
  OfflineCaptureResponse,
  OtaManifest,
  PersonaChoice,
  R1Mode,
  SeeSubMode,
} from "../../shared/protocol.js";
import { VaultStore, type VaultFolder, type VaultNote } from "./vault.js";
import { ConversationSession } from "./session.js";
import { McpManager } from "./tools/mcp.js";
import { ToolRegistry, type ToolContext } from "./tools/index.js";
import { GeminiProvider, inferEmotionFromText, normalizeEmotion } from "./stages/gemini.js";
import { MockLocalProvider } from "./stages/mock.js";
import { MuseBridgeManager, MuseRequestError } from "./stages/muse.js";
import type { LlmResult, VoicePipelineProvider } from "./stages/types.js";

// ---- Minimal .env loader (zero external deps) ------------------------------

function loadEnvFile(envPath: string): void {
  if (!fs.existsSync(envPath)) return;
  const lines = fs.readFileSync(envPath, "utf8").split(/\r?\n/);
  for (const raw of lines) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    const eq = line.indexOf("=");
    if (eq <= 0) continue;
    const key = line.slice(0, eq).trim();
    const val = line.slice(eq + 1).trim().replace(/^["']|["']$/g, "");
    if (!(key in process.env) || process.env[key] === "") {
      process.env[key] = val;
    }
  }
}

const GATEWAY_ROOT = path.resolve(import.meta.dirname, "..");
loadEnvFile(path.join(GATEWAY_ROOT, ".env"));

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || "0.0.0.0";
let DEVICE_TOKEN = process.env.DEVICE_TOKEN || "r1-dev-device-token-change-me";
const BRIDGE_TOKEN = process.env.BRIDGE_TOKEN || "r1-dev-bridge-token-change-me";
const ADMIN_TOKEN = process.env.ADMIN_TOKEN || "r1-dev-admin-token-change-me";
const APPROVAL_PIN = process.env.APPROVAL_PIN || "1234";
const VAULT_DIR = path.resolve(GATEWAY_ROOT, process.env.VAULT_DIR || "../vault");
const OTA_DIR = path.resolve(GATEWAY_ROOT, process.env.OTA_DIR || "../ota");
const MUSE_STATE_DIR = path.resolve(GATEWAY_ROOT, process.env.MUSE_STATE_DIR || "../muse-state");
const MUSE_PYTHON = process.env.MUSE_PYTHON || path.resolve(GATEWAY_ROOT, "../muse-venv/bin/python");

fs.mkdirSync(OTA_DIR, { recursive: true });
fs.mkdirSync(MUSE_STATE_DIR, { recursive: true });

const muse = new MuseBridgeManager({
  pythonBin: MUSE_PYTHON,
  stateDir: MUSE_STATE_DIR,
  stagesDir: path.join(GATEWAY_ROOT, "src/stages"),
});
if (muse.isPaired()) {
  muse.startChatWorker();
}

function parseEngineChoice(raw?: string): EngineChoice {
  const v = (raw || "").trim().toLowerCase();
  if (v === "edison" || v === "muse" || v === "auto") return v;
  return "auto";
}

function parsePersonaChoice(raw?: string): PersonaChoice {
  const v = (raw || "").trim().toLowerCase();
  if (v === "crisp" || v === "tutor" || v === "brainstorm" || v === "witty") return v;
  return "crisp";
}

let activeEngine: EngineChoice = parseEngineChoice(process.env.ACTIVE_ENGINE);
let activePersona: PersonaChoice = parsePersonaChoice(process.env.ACTIVE_PERSONA);

function persistEnvVar(key: string, value: string): void {
  const envPath = path.join(GATEWAY_ROOT, ".env");
  if (!fs.existsSync(envPath)) return;
  const cur = fs.readFileSync(envPath, "utf8");
  const re = new RegExp(`^${key}=.*`, "m");
  const next = re.test(cur) ? cur.replace(re, `${key}=${value}`) : `${cur.trimEnd()}\n${key}=${value}\n`;
  fs.writeFileSync(envPath, next, { mode: 0o600 });
}

function shouldUseMuse(mode: R1Mode): boolean {
  if (mode !== "ask" && mode !== "see") return false;
  if (activeEngine === "edison") return false;
  if (activeEngine === "muse") return muse.isPaired();
  // auto: use Muse when paired & live-connected, otherwise Edison (Gemini + Tools + Vault)
  return muse.isPaired() && muse.connected;
}

function availableEngines(): EngineChoice[] {
  return muse.isPaired() ? ["edison", "muse", "auto"] : ["edison"];
}

function activeProviderLabel(): string {
  if (activeEngine === "edison") {
    return provider.name;
  }
  if (muse.isPaired() && (activeEngine === "muse" || muse.connected)) {
    return `${muse.museName.toLowerCase()}+11labs`;
  }
  return provider.name;
}

const vault = new VaultStore(VAULT_DIR);
const session = new ConversationSession();
const mcp = new McpManager();
void mcp.loadFromFile(path.join(GATEWAY_ROOT, "mcp.json"));

const USER_TZ = process.env.USER_TZ || "America/Chicago";

const provider: VoicePipelineProvider = process.env.GEMINI_API_KEY
  ? new GeminiProvider({
      apiKey: process.env.GEMINI_API_KEY,
      model: process.env.GEMINI_MODEL || "gemini-4-hydrogen",
      ttsModel: process.env.GEMINI_TTS_MODEL || "gemini-3.8-flash-tts",
      ttsVoice: process.env.GEMINI_TTS_VOICE || "Kore",
      timeZone: USER_TZ,
      elevenLabsApiKey: process.env.ELEVENLABS_API_KEY || "",
      elevenLabsVoiceId: process.env.ELEVENLABS_VOICE_ID || "",
      elevenLabsModelId: process.env.ELEVENLABS_MODEL_ID || "",
    })
  : new MockLocalProvider();

// Asynchronous semantic embedding indexer for Vault 2.0 hybrid search
if (provider instanceof GeminiProvider) {
  vault.setNoteMutationHook((note) => {
    void provider
      .embedText(`${note.title}\n${note.tags.join(" ")}\n${note.body}`)
      .then((res) => {
        if (res) vault.setEmbedding(note.id, res.model, res.values);
      })
      .catch(() => {});
  });
}

function localDateKey(d = new Date()): string {
  const parts = new Intl.DateTimeFormat("en-CA", {
    timeZone: USER_TZ,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(d);
  const y = parts.find((p) => p.type === "year")?.value ?? "2026";
  const m = parts.find((p) => p.type === "month")?.value ?? "01";
  const day = parts.find((p) => p.type === "day")?.value ?? "01";
  return `${y}-${m}-${day}`;
}

async function generateDailyDigest(dateStr?: string): Promise<VaultNote> {
  const day = dateStr && /^\d{4}-\d{2}-\d{2}$/.test(dateStr) ? dateStr : localDateKey();
  const notes = vault.notesForDate(day);
  if (notes.length === 0) {
    return vault.upsertDailyDigest(day, `No captures recorded on ${day} yet.`);
  }
  const rawRollup = notes
    .map((n) => `### [${n.folder.toUpperCase()}] ${n.title}\n${n.body.slice(0, 500)}`)
    .join("\n\n");

  let digestBody: string;
  if (provider instanceof GeminiProvider) {
    try {
      digestBody = await provider.summarizeText(
        "Distill these personal captures from today into a clean, concise Obsidian Daily Digest with 3 short sections: ## Highlights, ## Open Action Items (using `- [ ]` checkboxes), and ## Notes Index. Keep it scannable for a pocket screen.",
        `Date: ${day}\n\n${rawRollup}`
      );
    } catch {
      digestBody = `## Captures (${notes.length})\n\n${notes.map((n) => `- **${n.title}** (${n.folder})`).join("\n")}`;
    }
  } else {
    digestBody = `## Captures (${notes.length})\n\n${notes
      .map((n) => `- **${n.title}** (${n.folder}): ${n.body.slice(0, 120)}`)
      .join("\n")}`;
  }
  return vault.upsertDailyDigest(day, digestBody);
}

// Automated evening digest scheduler (runs once after 21:00 local time if notes exist)
let lastAutoDigestDay = "";
setInterval(() => {
  try {
    const hourStr = new Intl.DateTimeFormat("en-US", {
      timeZone: USER_TZ,
      hour: "numeric",
      hour12: false,
    }).format(new Date());
    const hour = Number(hourStr);
    const today = localDateKey();
    if (hour >= 21 && lastAutoDigestDay !== today && vault.notesForDate(today).length > 0) {
      lastAutoDigestDay = today;
      void generateDailyDigest(today).then((n) => {
        console.log(`[vault] auto-generated evening daily digest: ${n.relPath}`);
      });
    }
  } catch {}
}, 15 * 60_000).unref();

const toolRegistry = new ToolRegistry({
  vault,
  mcp,
  enqueueAgentJob: (prompt, worker) => enqueueAgentJob(prompt, worker),
  webSearchFn: provider instanceof GeminiProvider ? (q) => provider.webSearch(q) : undefined,
  embedTextFn: provider instanceof GeminiProvider ? (t) => provider.embedText(t) : undefined,
  dailyDigestFn: (d) => generateDailyDigest(d),
  setTimerFn: (label, durationSec) => {
    const id = `tmr_${crypto.randomBytes(4).toString("hex")}`;
    const fireAtMs = Date.now() + durationSec * 1000;
    sendDevice({
      type: "timer_set",
      id,
      label,
      duration_sec: durationSec,
      fire_at_ms: fireAtMs,
    });
    return { id, label, duration_sec: durationSec, fire_at_ms: fireAtMs };
  },
  cancelTimerFn: (id) => {
    sendDevice({ type: "timer_cancel", id });
    return { cancelled: true };
  },
});

// Wire bidirectional Meta Muse device skills & proactive push notifications (Phase 5)
muse.setRuntimeHooks({
  onProactiveMessage: (msg) => {
    const body = (msg.reply || "").trim().slice(0, 2400);
    if (!body) return;
    const source = (msg.museName || "Muse").slice(0, 32);
    const title = inferProactiveTitle(source, body);
    const emotion = inferEmotionFromText(body);
    deliverOrQueueProactivePush({
      id: msg.id,
      source,
      title,
      body,
      emotion,
      speak: Boolean(msg.speak),
    });
  },
  onCommandInvoke: async (name, params) => {
    if (name === "r1.buzz") {
      const pattern = String(params.pattern || "double");
      sendDevice({
        type: "r1_skill_invoke",
        call_id: `sk_${crypto.randomBytes(4).toString("hex")}`,
        skill: "r1.buzz",
        params: { pattern },
      });
      return { ok: true, payload: { buzzed: true, pattern, device_online: Boolean(deviceWs) } };
    }
    if (name === "r1.notify") {
      const title = String(params.title || "Muse").slice(0, 60);
      const body = String(params.body || "").slice(0, 2400);
      const emotion: EdisonEmotion = normalizeEmotion(String(params.emotion || "")) || inferEmotionFromText(body);
      const id = `push_${crypto.randomBytes(4).toString("hex")}`;
      const delivered = deliverOrQueueProactivePush({
        id,
        source: muse.museName || "Muse",
        title,
        body,
        emotion,
        speak: Boolean(params.speak),
      });
      return {
        ok: true,
        payload: {
          notified: true,
          id,
          device_online: delivered,
          queued_for_wakeup: !delivered,
        },
      };
    }
    if (name === "r1.set_timer") {
      const label = String(params.label || "Timer").slice(0, 48);
      const secs = Math.max(1, Math.min(86400, Math.round(Number(params.duration_seconds || 0))));
      if (!secs) return { ok: false, error: { code: "invalid_params", message: "duration_seconds required" } };
      const id = `tmr_${crypto.randomBytes(4).toString("hex")}`;
      const fireAtMs = Date.now() + secs * 1000;
      sendDevice({ type: "timer_set", id, label, duration_sec: secs, fire_at_ms: fireAtMs });
      return { ok: true, payload: { id, label, duration_seconds: secs } };
    }
    if (name === "vault.search") {
      const query = String(params.query || "").trim();
      const limit = Math.max(1, Math.min(10, Number(params.limit || 5)));
      const qEmb = query && provider instanceof GeminiProvider ? await provider.embedText(query) : null;
      const notes = vault.hybridSearch(query, qEmb?.values ?? null, limit).map((n) => ({
        id: n.id,
        rel_path: n.relPath,
        folder: n.folder,
        title: n.title,
        body: n.body.slice(0, 400),
      }));
      return { ok: true, payload: { count: notes.length, notes } };
    }
    if (name === "vault.append") {
      const title = String(params.title || "List").trim();
      const items = Array.isArray(params.items) ? params.items.map(String) : [];
      if (!items.length) return { ok: false, error: { code: "invalid_params", message: "items array required" } };
      const f = params.folder === "memos" || params.folder === "memory" ? params.folder : "lists";
      const note = vault.appendToNote({
        folder: f as VaultFolder,
        title,
        items,
        isChecklist: params.checklist !== undefined ? Boolean(params.checklist) : f === "lists",
      });
      return { ok: true, payload: { id: note.id, rel_path: note.relPath, title: note.title } };
    }
    return { ok: false, error: { code: "unknown_skill", message: `Unsupported command: ${name}` } };
  },
});

// ---- Active connections & turn buffers -------------------------------------

let deviceWs: WebSocket | null = null;
let bridgeWs: WebSocket | null = null;
let bridgeLastSeen = 0;

interface ActiveTurn {
  turnId: string;
  mode: R1Mode;
  seeSubMode?: SeeSubMode;
  targetLang?: string;
  sampleRate: number;
  audioChunks: Buffer[];
  jpegImage?: Buffer;
  cancelled: boolean;
  museRequestId?: string;
}

const activeTurns = new Map<string, ActiveTurn>();

// PIN brute-force rate-limiting (5 failed attempts -> 5-minute lockout)
const PIN_MAX_FAILS = 5;
const PIN_LOCKOUT_MS = 5 * 60_000;
let pinFailCount = 0;
let pinLockedUntilMs = 0;

interface QueuedProactivePush {
  id: string;
  source: string;
  title: string;
  body: string;
  emotion: EdisonEmotion;
  speak?: boolean;
  queued_at: number;
}

const PENDING_PUSHES_FILE = path.join(MUSE_STATE_DIR, "pending_pushes.json");
const PENDING_PUSH_TTL_MS = 24 * 60 * 60_000;
const PENDING_PUSH_MAX = 20;

function loadPendingPushes(): QueuedProactivePush[] {
  try {
    if (!fs.existsSync(PENDING_PUSHES_FILE)) return [];
    const parsed = JSON.parse(fs.readFileSync(PENDING_PUSHES_FILE, "utf8"));
    if (!Array.isArray(parsed)) return [];
    const cutoff = Date.now() - PENDING_PUSH_TTL_MS;
    return parsed.filter(
      (item): item is QueuedProactivePush =>
        Boolean(item && typeof item.id === "string" && typeof item.body === "string" && Number(item.queued_at) >= cutoff)
    );
  } catch {
    return [];
  }
}

let pendingProactivePushes: QueuedProactivePush[] = loadPendingPushes();

function savePendingPushes(): void {
  try {
    fs.writeFileSync(PENDING_PUSHES_FILE, JSON.stringify(pendingProactivePushes, null, 2), { mode: 0o600 });
  } catch (err) {
    console.error("[gateway] failed to persist pending pushes:", (err as Error).message);
  }
}

function inferProactiveTitle(source: string, body: string): string {
  const firstLine = body.split(/\r?\n/, 1)[0]?.trim() || "";
  const headingMatch = firstLine.match(/^(?:#{1,3}\s+|\*\*)([^*#\n]{3,48})(?:\*\*)?$/);
  if (headingMatch?.[1]) {
    return headingMatch[1].trim().slice(0, 60);
  }
  if (/\b(morning|daily|evening|weekly)?\s*briefing\b/i.test(body.slice(0, 200))) {
    return `${source} Briefing`.slice(0, 60);
  }
  return `${source} Update`.slice(0, 60);
}

function deliverOrQueueProactivePush(item: {
  id: string;
  source: string;
  title: string;
  body: string;
  emotion: EdisonEmotion;
  speak?: boolean;
}): boolean {
  if (deviceWs && deviceWs.readyState === WebSocket.OPEN) {
    sendDevice({
      type: "proactive_push",
      id: item.id,
      source: item.source,
      title: item.title,
      body: item.body,
      emotion: item.emotion,
    });
    if (item.speak && item.body && activeTurns.size === 0) {
      void streamTtsReplay(`push_${item.id}`, item.body);
    }
    return true;
  }

  // R1 is asleep or offline — persist so it appears immediately when the device wakes up.
  const cutoff = Date.now() - PENDING_PUSH_TTL_MS;
  pendingProactivePushes = pendingProactivePushes.filter((p) => p.queued_at >= cutoff && p.id !== item.id);
  pendingProactivePushes.push({
    ...item,
    queued_at: Date.now(),
  });
  if (pendingProactivePushes.length > PENDING_PUSH_MAX) {
    pendingProactivePushes = pendingProactivePushes.slice(-PENDING_PUSH_MAX);
  }
  savePendingPushes();
  console.log(`[gateway] queued proactive_push id=${item.id} (${item.title}) for R1 wake-up (${pendingProactivePushes.length} pending)`);
  return false;
}

function flushPendingProactivePushes(ws: WebSocket): void {
  if (!pendingProactivePushes.length) return;
  if (deviceWs !== ws || ws.readyState !== WebSocket.OPEN) return;
  const cutoff = Date.now() - PENDING_PUSH_TTL_MS;
  const toDeliver = pendingProactivePushes.filter((p) => p.queued_at >= cutoff);
  pendingProactivePushes = [];
  if (!toDeliver.length) {
    savePendingPushes();
    return;
  }
  console.log(`[gateway] flushing ${toDeliver.length} queued proactive_push message(s) to R1`);
  const remaining: QueuedProactivePush[] = [];
  for (let i = 0; i < toDeliver.length; i++) {
    const item = toDeliver[i];
    if (deviceWs !== ws || ws.readyState !== WebSocket.OPEN) {
      remaining.push(...toDeliver.slice(i));
      break;
    }
    sendDevice({
      type: "proactive_push",
      id: item.id,
      source: item.source,
      title: item.title,
      body: item.body,
      emotion: item.emotion,
    });
  }
  if (remaining.length) {
    pendingProactivePushes = [...remaining, ...pendingProactivePushes].slice(-PENDING_PUSH_MAX);
  }
  savePendingPushes();
}

function sendDevice(msg: GatewayToDeviceMsg): void {
  if (deviceWs && deviceWs.readyState === WebSocket.OPEN) {
    deviceWs.send(JSON.stringify(msg));
  }
}

function sendBridge(msg: GatewayToBridgeMsg): void {
  if (bridgeWs && bridgeWs.readyState === WebSocket.OPEN) {
    bridgeWs.send(JSON.stringify(msg));
  }
}

function isBridgeOnline(): boolean {
  return Boolean(bridgeWs && bridgeWs.readyState === WebSocket.OPEN && Date.now() - bridgeLastSeen < 60_000);
}

function broadcastAgentState(): void {
  sendDevice({
    type: "agent_update",
    mac_bridge_online: isBridgeOnline(),
    jobs: vault.listJobs(15),
  });
}

function readOtaManifest(): OtaManifest | null {
  const manifestPath = path.join(OTA_DIR, "latest.json");
  if (!fs.existsSync(manifestPath)) return null;
  try {
    return JSON.parse(fs.readFileSync(manifestPath, "utf8")) as OtaManifest;
  } catch {
    return null;
  }
}

function enqueueAgentJob(prompt: string, worker = "default"): AgentJob {
  const now = new Date().toISOString();
  const job: AgentJob = {
    job_id: `job_${crypto.randomBytes(4).toString("hex")}`,
    prompt,
    worker,
    status: "queued",
    summary: isBridgeOnline() ? "Dispatching to Mac bridge…" : "Queued on VPS (waiting for Mac bridge)",
    created_at: now,
    updated_at: now,
    approval: null,
  };
  vault.upsertJob(job);
  if (isBridgeOnline()) {
    sendBridge({ type: "job_dispatch", job });
  }
  broadcastAgentState();
  return job;
}

function flushQueuedJobsToBridge(): void {
  if (!isBridgeOnline()) return;
  const jobs = vault.listJobs(25).reverse();
  for (const job of jobs) {
    if (job.status === "queued") {
      sendBridge({ type: "job_dispatch", job });
    }
  }
}

function sendWelcome(): void {
  sendDevice({
    type: "welcome",
    server_time: new Date().toISOString(),
    provider: activeProviderLabel(),
    active_engine: activeEngine,
    available_engines: availableEngines(),
    active_persona: activePersona,
    mac_bridge_online: isBridgeOnline(),
    muse_paired: muse.isPaired(),
    muse_connected: muse.connected,
    latest_ota: readOtaManifest(),
  });
}

// ---- Turn processor --------------------------------------------------------

async function finishTurn(turn: ActiveTurn, textOverride?: string): Promise<void> {
  try {
    sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking" });

    const audioBuf = Buffer.concat(turn.audioChunks);
    let transcript = textOverride?.trim() || "";
    const useMuse = shouldUseMuse(turn.mode);
    const canDirectStream = !useMuse && typeof provider.reasonStream === "function";

    // Only run a separate STT round-trip when Muse or non-streaming provider requires text up front
    if (!transcript && audioBuf.length > 0 && !canDirectStream) {
      const stt = await provider.transcribe(audioBuf, turn.sampleRate);
      transcript = stt.transcript;
    }

    if (turn.cancelled) return;
    if (transcript) {
      sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking", transcript });
    }

    // Voice-triggered conversation reset
    if (transcript && /^(new conversation|start over|reset chat|clear conversation)\.?$/i.test(transcript)) {
      session.reset();
      const resetMsg = "Fresh conversation started.";
      sendDevice({
        type: "card",
        id: `card_${crypto.randomBytes(4).toString("hex")}`,
        mode: turn.mode,
        title: "New Conversation",
        body: resetMsg,
        created_at: new Date().toISOString(),
      });
      await streamPlainTts(turn, resetMsg, transcript);
      sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "done", transcript });
      return;
    }

    const recentVisual = !turn.jpegImage ? session.getRecentVisual() : null;
    const history = session.getHistory();
    let result: LlmResult | undefined;
    let streamedTtsAlready = false;
    let ttsSeq = 0;
    let speakingSent = false;
    let ttsChain = Promise.resolve();

    const enqueueSentenceTts = (sentence: string) => {
      const clean = sentence.trim();
      if (!clean || turn.cancelled) return;
      streamedTtsAlready = true;
      ttsChain = ttsChain.then(async () => {
        if (turn.cancelled) return;
        if (!speakingSent) {
          speakingSent = true;
          sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "speaking", transcript });
        }
        for await (const chunk of provider.synthesize(clean)) {
          if (turn.cancelled) break;
          sendDevice({
            type: "tts_chunk",
            turn_id: turn.turnId,
            seq: ttsSeq++,
            pcm_b64: chunk.pcm16.toString("base64"),
            sample_rate: chunk.sampleRate,
          });
        }
      });
    };

    if (useMuse) {
      try {
        const img = turn.jpegImage ?? recentVisual?.jpeg;
        const museReqId = `m_${crypto.randomBytes(5).toString("hex")}`;
        turn.museRequestId = museReqId;
        const museResp = await muse.askMuse(transcript || (img ? "What do you see?" : "Hello"), img, {
          requestId: museReqId,
          onStatus: (label) => {
            if (!turn.cancelled && label) {
              sendDevice({ type: "tool_status", turn_id: turn.turnId, tool: "muse", label });
            }
          },
        });
        const museName = museResp.museName || "Muse";
        if (museResp.pending) {
          // Muse accepted the request and is still working or awaiting iPhone approval.
          // Never fall back to Gemini here, or Gemini will contradict Muse while Muse proceeds.
          const spoken = museResp.reply
            ? museResp.reply
            : museResp.reason === "awaiting_approval"
              ? `${museName} needs your approval in the Muse app on your phone. I'll update you here once it's done.`
              : `${museName} is still working on that. Check the Muse app on your phone in case it needs your approval—I'll update you here when it finishes.`;
          const emotion: EdisonEmotion = "focused";
          sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion });
          result = {
            title: museResp.reason === "awaiting_approval" ? `${museName} · Approval Needed` : `${museName} · Working`,
            spokenReply: spoken,
            cardBody: museResp.lastStatus && !museResp.reply ? `${spoken}\n\nStatus: ${museResp.lastStatus}` : spoken,
            transcript,
            emotion,
          };
        } else {
          const emotion = inferEmotionFromText(museResp.reply);
          sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion });
          result = {
            title: museName,
            spokenReply: museResp.reply,
            cardBody: museResp.reply,
            transcript,
            emotion,
          };
        }
      } catch (museErr) {
        const err = museErr instanceof MuseRequestError ? museErr : new MuseRequestError((museErr as Error).message);
        if (err.cancelled || turn.cancelled) {
          return;
        }
        if (err.delivered) {
          // Request already reached Muse — never fall back to Gemini.
          const museName = muse.museName || "Muse";
          const msg = `${museName} received your request and is still working on it. Check the Muse app on your phone for any approval prompt or update.`;
          console.warn("[gateway] Muse turn pending after delivery (no Gemini fallback):", err.message);
          sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion: "focused" });
          result = {
            title: `${museName} · Pending`,
            spokenReply: msg,
            cardBody: msg,
            transcript,
            emotion: "focused",
          };
        } else if (activeEngine === "muse") {
          // User explicitly selected Muse — do not silently answer as Gemini.
          const museName = muse.museName || "Muse";
          const msg = `${museName} isn't reachable right now. Try again in a moment, or switch engines to Auto or Edison.`;
          console.error("[gateway] Muse-only turn failed before delivery:", err.message);
          sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion: "warning" });
          result = {
            title: `${museName} Offline`,
            spokenReply: msg,
            cardBody: `${msg}\n\n(${err.message})`,
            transcript,
            emotion: "warning",
          };
        } else {
          // Auto mode and request failed before reaching Muse — safe to fall back to Gemini.
          console.error("[gateway] Muse turn fallback to Edison (pre-delivery error):", err.message);
        }
      }
    }

    const toolCtx: ToolContext = {
      mode: turn.mode,
      jpegImage: turn.jpegImage,
      savedVaultNotes: [],
      queuedJobIds: [],
      onToolStatus: (tool, label) => {
        if (!turn.cancelled) {
          sendDevice({ type: "tool_status", turn_id: turn.turnId, tool, label });
        }
      },
    };

    if (!result && typeof provider.reasonStream === "function") {
      const vaultContext = transcript ? vault.search(transcript, 4) : vault.recentNotes(4);
      result = await provider.reasonStream(
        {
          mode: turn.mode,
          seeSubMode: turn.seeSubMode,
          targetLang: turn.targetLang,
          persona: activePersona,
          pcm16Audio: audioBuf,
          sampleRate: turn.sampleRate,
          jpegImage: turn.jpegImage,
          recentVisualJpeg: recentVisual?.jpeg,
          textOverride,
          vaultContext,
          userProfile: vault.getProfile(),
          history,
          toolRegistry,
          toolContext: toolCtx,
        },
        transcript,
        {
          onTranscript: (t) => {
            if (!transcript && t) {
              transcript = t;
              sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking", transcript });
            }
          },
          onEmotion: (emotion) => {
            if (!turn.cancelled) {
              sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion });
            }
          },
          onSentence: enqueueSentenceTts,
          isCancelled: () => turn.cancelled,
        }
      );
      if (result.transcript && !transcript) {
        transcript = result.transcript;
      }
    }

    if (!result) {
      if (!transcript && audioBuf.length > 0) {
        const stt = await provider.transcribe(audioBuf, turn.sampleRate);
        transcript = stt.transcript;
        if (transcript) {
          sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking", transcript });
        }
      }
      const vaultContext = vault.search(transcript || turn.mode, 4);
      result = await provider.reason(
        {
          mode: turn.mode,
          seeSubMode: turn.seeSubMode,
          targetLang: turn.targetLang,
          persona: activePersona,
          pcm16Audio: audioBuf,
          sampleRate: turn.sampleRate,
          jpegImage: turn.jpegImage,
          recentVisualJpeg: recentVisual?.jpeg,
          textOverride,
          vaultContext,
          history,
        },
        transcript
      );
    }

    if (turn.cancelled) return;

    const meta: Record<string, string> = {};
    if (result.saveToVault) {
      const saved = vault.saveNote({
        folder: result.saveToVault.folder,
        title: result.saveToVault.title,
        body: result.saveToVault.body,
        tags: result.saveToVault.tags,
        imageBytes: turn.jpegImage,
        sourceMode: turn.mode,
      });
      meta.vault_note = saved.relPath;
    } else if (toolCtx.savedVaultNotes.length > 0) {
      meta.vault_note = toolCtx.savedVaultNotes[0];
    }

    if (result.agentTask) {
      const job = enqueueAgentJob(result.agentTask.prompt, result.agentTask.worker);
      meta.job_id = job.job_id;
    } else if (toolCtx.queuedJobIds.length > 0) {
      meta.job_id = toolCtx.queuedJobIds[0];
    }

    // Record multi-turn memory + retain recent SEE JPEG for follow-ups
    session.recordExchange(
      turn.mode,
      transcript || (turn.jpegImage ? "[camera photo]" : ""),
      result.cardBody || result.spokenReply,
      turn.jpegImage
    );

    sendDevice({
      type: "card",
      id: `card_${crypto.randomBytes(4).toString("hex")}`,
      mode: turn.mode,
      title: result.title,
      body: result.cardBody,
      created_at: new Date().toISOString(),
      meta,
    });

    if (streamedTtsAlready) {
      await ttsChain;
      if (!turn.cancelled) {
        sendDevice({
          type: "tts_chunk",
          turn_id: turn.turnId,
          seq: ttsSeq,
          pcm_b64: "",
          sample_rate: 24000,
          final: true,
        });
      }
    } else if (result.spokenReply && !turn.cancelled) {
      await streamPlainTts(turn, result.spokenReply, transcript);
    }

    sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "done", transcript });
  } catch (err) {
    const message = (err as Error).message || "turn failed";
    console.error("[gateway] turn error:", message);
    sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "error", error: message });
  } finally {
    activeTurns.delete(turn.turnId);
  }
}

async function streamPlainTts(turn: ActiveTurn, text: string, transcript?: string): Promise<void> {
  sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "speaking", transcript });
  let seq = 0;
  for await (const chunk of provider.synthesize(text)) {
    if (turn.cancelled) break;
    sendDevice({
      type: "tts_chunk",
      turn_id: turn.turnId,
      seq: seq++,
      pcm_b64: chunk.pcm16.toString("base64"),
      sample_rate: chunk.sampleRate,
    });
  }
  if (!turn.cancelled) {
    sendDevice({
      type: "tts_chunk",
      turn_id: turn.turnId,
      seq,
      pcm_b64: "",
      sample_rate: 24000,
      final: true,
    });
  }
}

async function streamTtsReplay(turnId: string, text: string): Promise<void> {
  const clean = text.trim().slice(0, 2000);
  if (!clean) return;
  const turn: ActiveTurn = {
    turnId,
    mode: "ask",
    sampleRate: 16000,
    audioChunks: [],
    cancelled: false,
  };
  activeTurns.set(turnId, turn);
  try {
    sendDevice({ type: "turn_state", turn_id: turnId, state: "speaking" });
    let seq = 0;
    for await (const chunk of provider.synthesize(clean)) {
      if (turn.cancelled) break;
      sendDevice({
        type: "tts_chunk",
        turn_id: turnId,
        seq: seq++,
        pcm_b64: chunk.pcm16.toString("base64"),
        sample_rate: chunk.sampleRate,
      });
    }
    if (!turn.cancelled) {
      sendDevice({
        type: "tts_chunk",
        turn_id: turnId,
        seq,
        pcm_b64: "",
        sample_rate: 24000,
        final: true,
      });
    }
    sendDevice({ type: "turn_state", turn_id: turnId, state: "done" });
  } catch (err) {
    console.error("[gateway] tts_replay error:", (err as Error).message);
    sendDevice({ type: "turn_state", turn_id: turnId, state: "error", error: (err as Error).message });
  } finally {
    activeTurns.delete(turnId);
  }
}

// ---- HTTP server (REST + OTA + Remote Revoke) ------------------------------

function getBearer(req: http.IncomingMessage): string {
  const auth = req.headers.authorization || "";
  if (auth.startsWith("Bearer ")) return auth.slice(7).trim();
  const url = new URL(req.url || "/", "http://localhost");
  return url.searchParams.get("token") || "";
}

async function readJsonBody(req: http.IncomingMessage, maxBytes = 15 * 1024 * 1024): Promise<unknown> {
  const chunks: Buffer[] = [];
  let total = 0;
  for await (const chunk of req) {
    const b = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    total += b.length;
    if (total > maxBytes) throw new Error("body_too_large");
    chunks.push(b);
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function writeJson(res: http.ServerResponse, code: number, payload: unknown): void {
  const body = JSON.stringify(payload);
  res.writeHead(code, { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(body) });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);

    if (req.method === "GET" && url.pathname === "/health") {
      return writeJson(res, 200, {
        ok: true,
        provider: activeProviderLabel(),
        active_engine: activeEngine,
        available_engines: availableEngines(),
        active_persona: activePersona,
        muse_skills: muse.registeredSkills,
        session_turns: session.turnCount(),
        mcp_tools: mcp.listTools().map((t) => t.fullName),
        device_online: Boolean(deviceWs && deviceWs.readyState === WebSocket.OPEN),
        pending_pushes: pendingProactivePushes.length,
        mac_bridge_online: isBridgeOnline(),
        muse_paired: muse.isPaired(),
        muse_connected: muse.connected,
        muse_name: muse.museName,
        vault: vault.stats(),
        jobs_count: vault.listJobs(100).length,
        ota: readOtaManifest(),
      });
    }

    if (req.method === "POST" && url.pathname === "/api/engine") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { engine?: string };
      const chosen = parseEngineChoice(body.engine);
      activeEngine = chosen;
      persistEnvVar("ACTIVE_ENGINE", activeEngine);
      sendWelcome();
      return writeJson(res, 200, {
        ok: true,
        active_engine: activeEngine,
        provider: activeProviderLabel(),
        available_engines: availableEngines(),
      });
    }

    if (req.method === "POST" && url.pathname === "/api/persona") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { persona?: string };
      activePersona = parsePersonaChoice(body.persona);
      persistEnvVar("ACTIVE_PERSONA", activePersona);
      sendWelcome();
      return writeJson(res, 200, { ok: true, active_persona: activePersona });
    }

    if (req.method === "POST" && url.pathname === "/api/push") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as {
        title?: string;
        body?: string;
        source?: string;
        emotion?: string;
        speak?: boolean;
      };
      const text = (body.body || "").trim();
      if (!text) return writeJson(res, 400, { ok: false, error: "missing_body" });
      const id = `push_${crypto.randomBytes(4).toString("hex")}`;
      const emotion = normalizeEmotion(body.emotion) || inferEmotionFromText(text);
      const delivered = deliverOrQueueProactivePush({
        id,
        source: (body.source || "Gateway").slice(0, 32),
        title: (body.title || "Notification").slice(0, 60),
        body: text.slice(0, 2400),
        emotion,
        speak: Boolean(body.speak),
      });
      return writeJson(res, 200, { ok: true, id, device_online: delivered, queued: !delivered });
    }

    if (req.method === "POST" && url.pathname === "/api/offline/capture") {
      if (getBearer(req) !== DEVICE_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as OfflineCaptureRequest;
      if (!body.capture_id || !body.sha256) {
        return writeJson(res, 400, { ok: false, error: "missing_capture_id_or_sha256" });
      }

      // Idempotent receipt check
      const existing = vault.getOfflineReceipt(body.capture_id);
      if (existing) {
        const resp: OfflineCaptureResponse = {
          ok: true,
          capture_id: body.capture_id,
          sha256: existing.sha256,
          note_path: existing.note_path,
          title: existing.title,
          summary: existing.summary,
        };
        return writeJson(res, 200, resp);
      }

      const audioBuf = body.audio_b64 ? Buffer.from(body.audio_b64, "base64") : Buffer.alloc(0);
      const jpegBuf = body.jpeg_b64 ? Buffer.from(body.jpeg_b64, "base64") : Buffer.alloc(0);
      const hashInput = audioBuf.length > 0 ? audioBuf : jpegBuf.length > 0 ? jpegBuf : Buffer.from(body.text_note || "");
      const computedSha = crypto.createHash("sha256").update(hashInput).digest("hex");
      if (computedSha.toLowerCase() !== body.sha256.toLowerCase()) {
        return writeJson(res, 422, { ok: false, error: "sha256_mismatch", expected: body.sha256, computed: computedSha });
      }

      let transcript = body.text_note?.trim() || "";
      if (!transcript && audioBuf.length > 0) {
        transcript = (await provider.transcribe(audioBuf, body.sample_rate || 16000)).transcript;
      }

      const llm = await provider.reason(
        {
          mode: body.mode || "memo",
          pcm16Audio: audioBuf,
          sampleRate: body.sample_rate || 16000,
          jpegImage: jpegBuf.length > 0 ? jpegBuf : undefined,
          textOverride: transcript,
          vaultContext: [],
        },
        transcript
      );

      const saved = vault.saveNote({
        folder: body.mode === "see" ? "vision" : "memos",
        title: llm.saveToVault?.title || llm.title || "Offline Capture",
        body: llm.saveToVault?.body || llm.cardBody,
        tags: [...(llm.saveToVault?.tags ?? []), "offline-sync"],
        createdAt: body.recorded_at || new Date().toISOString(),
        imageBytes: jpegBuf.length > 0 ? jpegBuf : undefined,
        sourceMode: body.mode || "memo",
      });

      vault.saveOfflineReceipt(body.capture_id, computedSha, saved.relPath, saved.title, llm.spokenReply);
      const resp: OfflineCaptureResponse = {
        ok: true,
        capture_id: body.capture_id,
        sha256: computedSha,
        note_path: saved.relPath,
        title: saved.title,
        summary: llm.spokenReply,
      };
      return writeJson(res, 200, resp);
    }

    if (req.method === "GET" && url.pathname === "/api/voices") {
      if (getBearer(req) !== DEVICE_TOKEN && getBearer(req) !== ADMIN_TOKEN) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const el = provider instanceof GeminiProvider ? provider.getElevenLabs() : null;
      if (!el) return writeJson(res, 200, { ok: true, current_id: "", voices: [] });
      const voices = await el.listVoices();
      return writeJson(res, 200, { ok: true, current_id: el.voiceId, voices });
    }

    if (req.method === "POST" && url.pathname === "/api/voices/select") {
      if (getBearer(req) !== DEVICE_TOKEN && getBearer(req) !== ADMIN_TOKEN) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const body = (await readJsonBody(req)) as { voice_id?: string };
      const voiceId = (body.voice_id || "").trim();
      if (!/^[A-Za-z0-9_-]{8,64}$/.test(voiceId)) {
        return writeJson(res, 400, { ok: false, error: "invalid_voice_id" });
      }
      const el = provider instanceof GeminiProvider ? provider.getElevenLabs() : null;
      if (!el) return writeJson(res, 400, { ok: false, error: "elevenlabs_not_configured" });
      el.setVoiceId(voiceId);
      // Persist to .env so it survives VPS restarts without disconnecting active WS
      const envPath = path.join(GATEWAY_ROOT, ".env");
      if (fs.existsSync(envPath)) {
        const cur = fs.readFileSync(envPath, "utf8");
        const next = /^ELEVENLABS_VOICE_ID=/m.test(cur)
          ? cur.replace(/^ELEVENLABS_VOICE_ID=.*/m, `ELEVENLABS_VOICE_ID=${voiceId}`)
          : `${cur.trimEnd()}\nELEVENLABS_VOICE_ID=${voiceId}\n`;
        fs.writeFileSync(envPath, next, { mode: 0o600 });
      }
      return writeJson(res, 200, { ok: true, voice_id: voiceId });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/search") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const q = url.searchParams.get("q") || "";
      const limit = Math.max(1, Math.min(30, Number(url.searchParams.get("limit") || 12)));
      const qEmb = q.trim() && provider instanceof GeminiProvider ? await provider.embedText(q) : null;
      return writeJson(res, 200, { ok: true, notes: vault.hybridSearch(q, qEmb?.values ?? null, limit) });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/recent") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const folder = url.searchParams.get("folder") || "";
      const limit = Math.max(1, Math.min(50, Number(url.searchParams.get("limit") || 20)));
      return writeJson(res, 200, { ok: true, notes: vault.listNotes({ folder, limit }) });
    }

    if (req.method === "GET" && url.pathname.startsWith("/api/vault/note/")) {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const noteId = decodeURIComponent(url.pathname.slice("/api/vault/note/".length));
      const note = vault.getNote(noteId);
      if (!note) return writeJson(res, 404, { ok: false, error: "note_not_found" });
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/append") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as {
        folder?: string;
        title?: string;
        items?: string[];
        checklist?: boolean;
      };
      const title = (body.title || "").trim();
      const items = Array.isArray(body.items) ? body.items.map(String) : [];
      if (!title || items.length === 0) return writeJson(res, 400, { ok: false, error: "missing_title_or_items" });
      const f = body.folder === "memos" || body.folder === "memory" ? body.folder : "lists";
      const note = vault.appendToNote({
        folder: f as VaultFolder,
        title,
        items,
        isChecklist: body.checklist !== undefined ? Boolean(body.checklist) : f === "lists",
      });
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/checklist/toggle") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { note_id?: string; line_index?: number };
      if (!body.note_id || typeof body.line_index !== "number") {
        return writeJson(res, 400, { ok: false, error: "missing_note_id_or_line_index" });
      }
      const resToggle = vault.toggleChecklistItem(body.note_id, body.line_index);
      if (!resToggle) return writeJson(res, 404, { ok: false, error: "checklist_item_not_found" });
      return writeJson(res, 200, { ok: true, ...resToggle });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/digest") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req).catch(() => ({}))) as { date?: string };
      const note = await generateDailyDigest(body.date);
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/profile") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      return writeJson(res, 200, { ok: true, profile: vault.getProfile(8000) });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/profile") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { fact?: string };
      if (!body.fact?.trim()) return writeJson(res, 400, { ok: false, error: "missing_fact" });
      return writeJson(res, 200, { ok: true, ...vault.appendProfileFact(body.fact) });
    }

    if (req.method === "POST" && url.pathname === "/api/memo/long") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req, 32 * 1024 * 1024)) as {
        title?: string;
        transcript?: string;
        audio_b64?: string;
        sample_rate?: number;
      };
      let transcript = (body.transcript || "").trim();
      if (!transcript && body.audio_b64) {
        const audioBuf = Buffer.from(body.audio_b64, "base64");
        transcript = (await provider.transcribe(audioBuf, body.sample_rate || 16000)).transcript;
      }
      if (!transcript) return writeJson(res, 400, { ok: false, error: "missing_audio_or_transcript" });
      const title = (body.title || `Session Note ${localDateKey()}`).trim().slice(0, 72);
      let structured = `## Summary\n${transcript.slice(0, 600)}\n\n## Transcript\n${transcript}`;
      if (provider instanceof GeminiProvider) {
        try {
          structured = await provider.summarizeText(
            "Turn this long-form voice recording transcript into a structured Markdown note with sections: ## Summary, ## Key Points (bullets), and ## Action Items (`- [ ]` checkboxes). Keep it accurate and concise.",
            transcript
          );
        } catch {}
      }
      const note = vault.saveNote({
        folder: "memos",
        title,
        body: structured,
        tags: ["long-memo", "meeting"],
        sourceMode: "memo",
      });
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "POST" && url.pathname === "/api/tts") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { text?: string };
      const text = (body.text || "").trim().slice(0, 2000);
      if (!text) return writeJson(res, 400, { ok: false, error: "missing_text" });
      const pcmParts: Buffer[] = [];
      let sampleRate = 24000;
      for await (const chunk of provider.synthesize(text)) {
        sampleRate = chunk.sampleRate;
        pcmParts.push(chunk.pcm16);
      }
      const pcm = Buffer.concat(pcmParts);
      res.writeHead(200, {
        "Content-Type": "audio/pcm",
        "X-Sample-Rate": String(sampleRate),
        "Content-Length": pcm.length,
      });
      res.end(pcm);
      return;
    }

    if (req.method === "POST" && url.pathname === "/api/timer") {
      const tok = getBearer(req);
      if (tok !== DEVICE_TOKEN && tok !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { label?: string; duration_sec?: number };
      const secs = Math.max(1, Math.min(86400, Math.round(Number(body.duration_sec || 0))));
      if (!secs) return writeJson(res, 400, { ok: false, error: "invalid_duration" });
      const id = `tmr_${crypto.randomBytes(4).toString("hex")}`;
      const label = (body.label || "Timer").trim().slice(0, 48) || "Timer";
      const fireAtMs = Date.now() + secs * 1000;
      sendDevice({ type: "timer_set", id, label, duration_sec: secs, fire_at_ms: fireAtMs });
      return writeJson(res, 200, { ok: true, id, label, duration_sec: secs, fire_at_ms: fireAtMs });
    }

    if (req.method === "GET" && url.pathname === "/api/ota/latest.json") {
      if (getBearer(req) !== DEVICE_TOKEN && getBearer(req) !== ADMIN_TOKEN) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const manifest = readOtaManifest();
      if (!manifest) return writeJson(res, 404, { ok: false, error: "no_ota_published" });
      return writeJson(res, 200, manifest);
    }

    if (req.method === "GET" && url.pathname === "/api/ota/home.apk") {
      if (getBearer(req) !== DEVICE_TOKEN && getBearer(req) !== ADMIN_TOKEN) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const apkPath = path.join(OTA_DIR, "home.apk");
      if (!fs.existsSync(apkPath)) return writeJson(res, 404, { ok: false, error: "apk_not_found" });
      const st = fs.statSync(apkPath);
      res.writeHead(200, {
        "Content-Type": "application/vnd.android.package-archive",
        "Content-Length": st.size,
      });
      fs.createReadStream(apkPath).pipe(res);
      return;
    }

    if (req.method === "POST" && url.pathname === "/api/admin/revoke") {
      if (getBearer(req) !== ADMIN_TOKEN) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const newToken = `r1_revoked_${crypto.randomBytes(16).toString("hex")}`;
      DEVICE_TOKEN = newToken;
      if (deviceWs) {
        try {
          deviceWs.close(4001, "device_token_revoked");
        } catch {}
        deviceWs = null;
      }
      return writeJson(res, 200, { ok: true, revoked: true, new_device_token: newToken });
    }

    writeJson(res, 404, { ok: false, error: "not_found" });
  } catch (err) {
    writeJson(res, 500, { ok: false, error: (err as Error).message });
  }
});

// ---- WebSocket servers (/ws/device & /ws/bridge) ---------------------------

const wss = new WebSocketServer({ noServer: true, maxPayload: 12 * 1024 * 1024 });

server.on("upgrade", (req, socket, head) => {
  const url = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);
  const token = getBearer(req);

  if (url.pathname === "/ws/device") {
    if (token !== DEVICE_TOKEN) {
      socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n");
      socket.destroy();
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => handleDeviceSocket(ws));
    return;
  }

  if (url.pathname === "/ws/bridge") {
    if (token !== BRIDGE_TOKEN) {
      socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n");
      socket.destroy();
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => handleBridgeSocket(ws));
    return;
  }

  socket.write("HTTP/1.1 404 Not Found\r\n\r\n");
  socket.destroy();
});

function handleDeviceSocket(ws: WebSocket): void {
  if (deviceWs && deviceWs !== ws) {
    try {
      deviceWs.close(1000, "replaced");
    } catch {}
  }
  deviceWs = ws;
  console.log("[gateway] R1 device connected");

  sendWelcome();
  broadcastAgentState();

  ws.on("message", (raw) => {
    let msg: DeviceToGatewayMsg;
    try {
      msg = JSON.parse(raw.toString("utf8")) as DeviceToGatewayMsg;
    } catch {
      return;
    }

    switch (msg.type) {
      case "ping":
        sendDevice({ type: "pong" });
        break;
      case "hello":
        console.log(`[gateway] hello from ${msg.device_id} v${msg.app_version}`);
        if (pendingProactivePushes.length > 0) {
          setTimeout(() => flushPendingProactivePushes(ws), 150);
        }
        break;
      case "turn_start":
        activeTurns.set(msg.turn_id, {
          turnId: msg.turn_id,
          mode: msg.mode,
          seeSubMode: msg.see_submode,
          targetLang: msg.target_lang,
          sampleRate: msg.sample_rate || 16000,
          audioChunks: [],
          cancelled: false,
        });
        sendDevice({ type: "turn_state", turn_id: msg.turn_id, state: "listening" });
        break;
      case "audio_chunk": {
        const t = activeTurns.get(msg.turn_id);
        if (t && !t.cancelled && msg.pcm_b64) {
          t.audioChunks.push(Buffer.from(msg.pcm_b64, "base64"));
        }
        break;
      }
      case "image_frame": {
        const t = activeTurns.get(msg.turn_id);
        if (t && !t.cancelled && msg.jpeg_b64) {
          t.jpegImage = Buffer.from(msg.jpeg_b64, "base64");
        }
        break;
      }
      case "turn_end": {
        const t = activeTurns.get(msg.turn_id);
        if (t && !t.cancelled) {
          void finishTurn(t, msg.text_override);
        }
        break;
      }
      case "barge_in": {
        const t = activeTurns.get(msg.turn_id);
        if (t) {
          t.cancelled = true;
          if (t.museRequestId) {
            muse.cancelRequest(t.museRequestId);
          }
          activeTurns.delete(msg.turn_id);
        }
        break;
      }
      case "tts_replay": {
        if (msg.turn_id && msg.text) {
          void streamTtsReplay(msg.turn_id, msg.text);
        }
        break;
      }
      case "session_reset": {
        session.reset();
        console.log("[gateway] conversation session reset by device");
        break;
      }
      case "set_engine": {
        activeEngine = parseEngineChoice(msg.engine);
        persistEnvVar("ACTIVE_ENGINE", activeEngine);
        console.log(`[gateway] active engine switched to ${activeEngine} (provider=${activeProviderLabel()})`);
        sendWelcome();
        break;
      }
      case "set_persona": {
        activePersona = parsePersonaChoice(msg.persona);
        persistEnvVar("ACTIVE_PERSONA", activePersona);
        console.log(`[gateway] active persona switched to ${activePersona}`);
        sendWelcome();
        break;
      }
      case "agent_list":
        broadcastAgentState();
        break;
      case "muse_ble_start":
        muse.startPairing({
          onReady: (bleName) => sendDevice({ type: "muse_ble_ready", ble_name: bleName }),
          onTx: (hex) => sendDevice({ type: "muse_ble_tx", hex }),
          onDisconnect: (delay) => sendDevice({ type: "muse_ble_disconnect", delay }),
          onPaired: (username, bleName) => {
            sendDevice({ type: "muse_ble_paired", username, ble_name: bleName });
            sendWelcome();
          },
          onError: (error) => sendDevice({ type: "muse_ble_error", error }),
        });
        break;
      case "muse_ble_stop":
        muse.stopPairing();
        break;
      case "muse_ble_rx":
        muse.feedBleRx(msg.hex);
        break;
      case "muse_ble_mtu":
        muse.feedBleMtu(msg.mtu);
        break;
      case "muse_ble_disconnect":
        muse.feedBleDisconnect();
        break;
      case "agent_approve": {
        const job = vault.getJob(msg.job_id);
        if (!job || !job.approval || job.approval.approval_id !== msg.approval_id) {
          sendDevice({ type: "approval_result", approval_id: msg.approval_id, ok: false, error: "approval_not_found" });
          break;
        }
        if (msg.approved) {
          const nowMs = Date.now();
          if (pinLockedUntilMs > nowMs) {
            const secsLeft = Math.ceil((pinLockedUntilMs - nowMs) / 1000);
            sendDevice({
              type: "approval_result",
              approval_id: msg.approval_id,
              ok: false,
              error: `pin_locked_${secsLeft}s`,
            });
            break;
          }
          if (msg.pin !== APPROVAL_PIN) {
            pinFailCount++;
            if (pinFailCount >= PIN_MAX_FAILS) {
              pinLockedUntilMs = nowMs + PIN_LOCKOUT_MS;
              pinFailCount = 0;
              console.warn("[SECURITY] PIN approval gate locked for 5 minutes after 5 failed attempts");
              sendDevice({
                type: "approval_result",
                approval_id: msg.approval_id,
                ok: false,
                error: "pin_locked_300s",
              });
            } else {
              sendDevice({ type: "approval_result", approval_id: msg.approval_id, ok: false, error: "invalid_pin" });
            }
            break;
          }
          pinFailCount = 0;
          pinLockedUntilMs = 0;
        }
        job.approval = null;
        job.status = msg.approved ? "running" : "failed";
        job.summary = msg.approved ? "Approved on R1; resuming on Mac…" : "Rejected on R1";
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        sendBridge({
          type: "job_approval_decision",
          job_id: msg.job_id,
          approval_id: msg.approval_id,
          approved: msg.approved,
        });
        sendDevice({ type: "approval_result", approval_id: msg.approval_id, ok: true });
        broadcastAgentState();
        break;
      }
    }
  });

  ws.on("close", () => {
    if (deviceWs === ws) deviceWs = null;
    console.log("[gateway] R1 device disconnected");
  });
}

function handleBridgeSocket(ws: WebSocket): void {
  if (bridgeWs && bridgeWs !== ws) {
    try {
      bridgeWs.close(1000, "replaced");
    } catch {}
  }
  bridgeWs = ws;
  bridgeLastSeen = Date.now();
  console.log("[gateway] Mac bridge connected");

  const queuedCount = vault.listJobs(50).filter((j) => j.status === "queued").length;
  sendBridge({
    type: "bridge_welcome",
    server_time: new Date().toISOString(),
    queued_count: queuedCount,
  });
  flushQueuedJobsToBridge();
  broadcastAgentState();

  ws.on("message", (raw) => {
    bridgeLastSeen = Date.now();
    let msg: BridgeToGatewayMsg;
    try {
      msg = JSON.parse(raw.toString("utf8")) as BridgeToGatewayMsg;
    } catch {
      return;
    }

    switch (msg.type) {
      case "bridge_hello":
        console.log(`[gateway] bridge hello from ${msg.hostname} (${msg.capabilities.join(", ")})`);
        break;
      case "bridge_heartbeat":
        break;
      case "job_progress": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        job.status = msg.status;
        job.summary = msg.summary;
        job.log_tail = msg.log_tail;
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        broadcastAgentState();
        break;
      }
      case "job_request_approval": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        job.status = "awaiting_approval";
        job.summary = `Approval needed: ${msg.action}`;
        job.approval = {
          approval_id: msg.approval_id,
          action: msg.action,
          detail: msg.detail,
          requested_at: new Date().toISOString(),
        };
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        broadcastAgentState();
        break;
      }
      case "job_complete": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        job.status = msg.status;
        job.summary = msg.result.slice(0, 280);
        job.approval = null;
        job.updated_at = new Date().toISOString();
        const saved = vault.saveNote({
          folder: "agents",
          title: `Agent: ${job.prompt.slice(0, 48)}`,
          body: `Prompt: ${job.prompt}\nStatus: ${msg.status}\n\n${msg.result}`,
          tags: ["agent", msg.status],
          sourceMode: "agents",
        });
        job.vault_note = saved.relPath;
        vault.upsertJob(job);
        broadcastAgentState();
        sendDevice({
          type: "card",
          id: `card_${crypto.randomBytes(4).toString("hex")}`,
          mode: "agents",
          title: msg.status === "done" ? "Agent Complete" : "Agent Failed",
          body: msg.result.slice(0, 600),
          created_at: job.updated_at,
          meta: { job_id: job.job_id, vault_note: saved.relPath },
        });
        break;
      }
    }
  });

  ws.on("close", () => {
    if (bridgeWs === ws) bridgeWs = null;
    console.log("[gateway] Mac bridge disconnected");
    // Mark in-flight running jobs as interrupted if Mac sleeps/drops
    for (const job of vault.listJobs(20)) {
      if (job.status === "running") {
        job.status = "interrupted";
        job.summary = "Mac bridge disconnected mid-run";
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
      }
    }
    broadcastAgentState();
  });
}

server.listen(PORT, HOST, () => {
  console.log(`[r1-gateway] listening on http://${HOST}:${PORT}`);
  console.log(`[r1-gateway] provider=${provider.name}`);
  console.log(`[r1-gateway] vault=${vault.rootDir} (${vault.stats().total_notes} notes)`);
  console.log(`[r1-gateway] ota=${OTA_DIR}`);
  if (DEVICE_TOKEN.includes("change-me") || BRIDGE_TOKEN.includes("change-me") || ADMIN_TOKEN.includes("change-me")) {
    console.warn("[SECURITY WARNING] One or more default *-change-me tokens are active! Override in gateway/.env.");
  }
  if (APPROVAL_PIN === "1234") {
    console.warn("[SECURITY WARNING] Default APPROVAL_PIN=1234 is active! Set a custom 4-digit PIN in gateway/.env.");
  }
});
