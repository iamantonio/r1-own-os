import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { WebSocketServer, WebSocket } from "ws";
import type {
  AgentJob,
  BridgeToGatewayMsg,
  DeviceTelemetry,
  DeviceToGatewayMsg,
  EdisonEmotion,
  EngineChoice,
  GatewayToBridgeMsg,
  GatewayToDeviceMsg,
  HudInsight,
  MuseInputMode,
  MuseVoiceMode,
  OfflineCaptureRequest,
  OfflineCaptureResponse,
  OtaManifest,
  PersonaChoice,
  R1Mode,
  ReplyToContext,
  SeeSubMode,
} from "../../shared/protocol.js";
import { VaultStore, type VaultFolder, type VaultNote } from "./vault.js";
import { ConversationSession } from "./session.js";
import { McpManager } from "./tools/mcp.js";
import { ToolRegistry, type ToolContext } from "./tools/index.js";
import { MuseCommandGuard } from "./tools/muse_guard.js";
import {
  cleanSpokenText,
  GeminiProvider,
  inferEmotionFromText,
  normalizeEmotion,
  personaInstruction,
} from "./stages/gemini.js";
import { GeminiLiveTurn } from "./stages/gemini_live.js";
import { MockLocalProvider } from "./stages/mock.js";
import { Mp3ToPcm24kDecoder, MuseBridgeManager, MuseRequestError, pcm16ToWav } from "./stages/muse.js";
import type { LlmResult, VoicePipelineProvider } from "./stages/types.js";
import { TtsPipeline } from "./tts_pipeline.js";
import { classifyAutoRoute, matchInstantReflex, VISION_TRIGGER_RE } from "./reflex_router.js";
import { LifeOsStore } from "./life_os.js";
import { ProactivePulseScheduler } from "./proactive_pulse.js";
import { EgressLedger } from "./egress.js";
import { LocationService, asksAboutLocation, locationConfigFromEnv, parseDeviceLocationReport, type ResolvedLocation } from "./location.js";
import { makeAuth, timingSafeEqualStr } from "./auth.js";
import { loadEnvFile, persistEnvVarTo, readEnvFileVar, resolveDeviceToken, tokenFingerprint } from "./env.js";
import { startHeartbeat } from "./heartbeat.js";
import { PushQueue, inferProactiveTitle, type ProactivePush } from "./push_queue.js";
import { buildPersonalBriefing } from "./briefing.js";
import { MuseVaultScope } from "./muse_scope.js";
import { FRAME_CALL_AUDIO, FRAME_CALL_VIDEO, FRAME_TTS_DOWN, FRAME_TURN_AUDIO_UP, decodeTurnAudioFrame, encodeTtsPayload, frame } from "./frames.js";
import { readJsonBody, writeJson } from "./http_util.js";


// A stray rejected promise should be logged, not take down the gateway the R1,
// the bridge and Muse all depend on (Node exits on unhandled rejections by default).
process.on("unhandledRejection", (reason) => {
  console.error("[gateway] unhandled promise rejection:", reason);
});

const GATEWAY_ROOT = path.resolve(import.meta.dirname, "..");
/** Where settings are read from and written back to; tests point this at a temp file. */
const ENV_FILE = process.env.R1_ENV_FILE ? path.resolve(process.env.R1_ENV_FILE) : path.join(GATEWAY_ROOT, ".env");
loadEnvFile(ENV_FILE);

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || "0.0.0.0";
let DEVICE_TOKEN = process.env.DEVICE_TOKEN || "r1-dev-device-token-change-me";
{
  const resolved = resolveDeviceToken(DEVICE_TOKEN, readEnvFileVar(ENV_FILE, "DEVICE_TOKEN"), readEnvFileVar(ENV_FILE, "R1_REVOKED_DEVICE_TOKENS"));
  if (resolved.source === "file") {
    console.warn(`[SECURITY] DEVICE_TOKEN from the environment was revoked; using the token saved in ${ENV_FILE}.`);
  } else if (resolved.source === "locked") {
    console.warn(`[SECURITY] DEVICE_TOKEN was revoked and no replacement is saved; the R1 is locked out until a new DEVICE_TOKEN is set.`);
  }
  DEVICE_TOKEN = resolved.token;
}
const BRIDGE_TOKEN = process.env.BRIDGE_TOKEN || "r1-dev-bridge-token-change-me";
const ADMIN_TOKEN = process.env.ADMIN_TOKEN || "r1-dev-admin-token-change-me";
const APPROVAL_PIN = process.env.APPROVAL_PIN || "1234";
// One authorization check for every HTTP route and socket upgrade (constant-time).
// The device token can be rotated by revoke, hence the getter.
const auth = makeAuth(() => ({ admin: ADMIN_TOKEN, device: DEVICE_TOKEN, bridge: BRIDGE_TOKEN }));
const VAULT_DIR = path.resolve(GATEWAY_ROOT, process.env.VAULT_DIR || "../vault");
const OTA_DIR = path.resolve(GATEWAY_ROOT, process.env.OTA_DIR || "../ota");
const MUSE_STATE_DIR = path.resolve(GATEWAY_ROOT, process.env.MUSE_STATE_DIR || "../muse-state");
const MUSE_PYTHON = process.env.MUSE_PYTHON || path.resolve(GATEWAY_ROOT, "../muse-venv/bin/python");
/** Vault folders Meta's Muse cloud may search and read (MUSE_VAULT_FOLDERS). */
const museVaultScope = new MuseVaultScope(process.env.MUSE_VAULT_FOLDERS);
/** Jobs Muse dispatched itself: Muse may see their results even when agent output isn't shared. */
const museDispatchedJobs = new Set<string>();
/** Agent output is vault content (agents/ folder): Muse sees it only if that folder is shared or the job is its own. */
const museSeesJobOutput = (jobId: string) => museVaultScope.allows("agents") || museDispatchedJobs.has(jobId);

// Refuse to serve a network with well-known secrets. Loopback-only dev and the
// smoke test are fine; R1_ALLOW_INSECURE_DEFAULTS=1 is an explicit escape hatch.
{
  const insecure: string[] = [];
  if (DEVICE_TOKEN.includes("change-me")) insecure.push("DEVICE_TOKEN");
  if (BRIDGE_TOKEN.includes("change-me")) insecure.push("BRIDGE_TOKEN");
  if (ADMIN_TOKEN.includes("change-me")) insecure.push("ADMIN_TOKEN");
  // The R1 PIN pad takes exactly 4 digits; 1234, 4321 and one repeated digit
  // (0000 is what idle presses would enter) are the first guesses.
  if (!/^\d{4}$/.test(APPROVAL_PIN) || /^(\d)\1{3}$/.test(APPROVAL_PIN) || APPROVAL_PIN === "1234" || APPROVAL_PIN === "4321") {
    insecure.push("APPROVAL_PIN");
  }
  const loopback = HOST === "127.0.0.1" || HOST === "::1" || HOST === "localhost";
  if (insecure.length > 0 && !loopback && process.env.R1_ALLOW_INSECURE_DEFAULTS !== "1") {
    console.error(
      `[SECURITY] Refusing to listen on ${HOST}:${PORT} with default or invalid ${insecure.join(", ")}.\n` +
        `Set them in ${ENV_FILE} (tokens: e.g. \`openssl rand -hex 24\`; APPROVAL_PIN: 4 digits, not 1234, 4321 or one digit repeated),\n` +
        `or bind to loopback with HOST=127.0.0.1.`
    );
    process.exit(1);
  }
}

fs.mkdirSync(OTA_DIR, { recursive: true });
fs.mkdirSync(MUSE_STATE_DIR, { recursive: true });

const muse = new MuseBridgeManager({
  pythonBin: MUSE_PYTHON,
  stateDir: MUSE_STATE_DIR,
  stagesDir: path.join(GATEWAY_ROOT, "src/stages"),
});
const museCall = muse.createCallManager();
if (muse.isPaired()) {
  muse.startChatWorker();
}

function parseEngineChoice(raw?: string): EngineChoice {
  const v = (raw || "").trim().toLowerCase();
  if (v === "gemini") return "gemini";
  if (v === "live") return "live";
  if (v === "auto") return "auto";
  // Edison (Meta Muse) by default; without a paired Muse, turns fall back to Gemini.
  return "edison";
}

function parsePersonaChoice(raw?: string): PersonaChoice {
  const v = (raw || "").trim().toLowerCase();
  if (v === "jarvis" || v === "crisp" || v === "tutor" || v === "brainstorm" || v === "witty") return v;
  return "jarvis";
}

function parseMuseVoiceMode(raw?: string): MuseVoiceMode {
  return (raw || "").trim().toLowerCase() === "muse_native" ? "muse_native" : "elevenlabs";
}

function parseMuseInputMode(raw?: string): MuseInputMode {
  return (raw || "").trim().toLowerCase() === "native_voice" ? "native_voice" : "stt_text";
}

let activeEngine: EngineChoice = parseEngineChoice(process.env.ACTIVE_ENGINE);
let activePersona: PersonaChoice = parsePersonaChoice(process.env.ACTIVE_PERSONA);
let museVoiceMode: MuseVoiceMode = parseMuseVoiceMode(process.env.MUSE_VOICE_MODE);
let museInputMode: MuseInputMode = parseMuseInputMode(process.env.MUSE_INPUT_MODE);

function persistEnvVar(key: string, value: string, createIfMissing = false): void {
  persistEnvVarTo(ENV_FILE, key, value, createIfMissing);
}

function shouldUseMuse(mode: R1Mode): boolean {
  if (mode !== "ask" && mode !== "see") return false;
  if (activeEngine === "gemini" || activeEngine === "live") return false; // own engines only
  if (activeEngine === "edison") return muse.isPaired();
  // auto: use Edison (Meta Muse) when paired & live-connected, otherwise Gemini (Tools + Vault)
  return muse.isPaired() && muse.connected;
}

function availableEngines(): EngineChoice[] {
  // "live": ASK over the Gemini Live API (realtime speech in and out).
  const own: EngineChoice[] = provider instanceof GeminiProvider ? ["gemini", "live"] : ["gemini"];
  return muse.isPaired() ? [...own, "edison", "auto"] : own;
}

function activeProviderLabel(): string {
  if (activeEngine === "live" && provider instanceof GeminiProvider) return `gemini-live:${LIVE_MODEL}`;
  if (activeEngine === "gemini" || activeEngine === "live") {
    return provider.name;
  }
  if (muse.isPaired() && (activeEngine === "edison" || muse.connected)) {
    const voiceSuffix = museVoiceMode === "muse_native" ? "muse" : "11labs";
    return `${(muse.museName || "Edison").toLowerCase()}+${voiceSuffix}`;
  }
  return provider.name;
}

const vault = new VaultStore(VAULT_DIR);
const session = new ConversationSession();
const mcp = new McpManager();
void mcp.loadFromFile(path.join(GATEWAY_ROOT, "mcp.json"));

const USER_TZ = process.env.USER_TZ || "America/Chicago";
const lifeOs = new LifeOsStore(vault, USER_TZ);

function setTrackedTimer(label: string, durationSec: number): { id: string; label: string; duration_sec: number; fire_at_ms: number } {
  const id = `tmr_${crypto.randomBytes(4).toString("hex")}`;
  const fireAtMs = Date.now() + durationSec * 1000;
  const timer = { id, label, duration_sec: durationSec, fire_at_ms: fireAtMs };
  lifeOs.trackTimer(timer);
  sendDevice({ type: "timer_set", ...timer });
  pushHudState();
  return timer;
}

function cancelTrackedTimer(id?: string): { cancelled: boolean } {
  lifeOs.cancelTimer(id);
  sendDevice({ type: "timer_cancel", id });
  pushHudState();
  return { cancelled: true };
}

async function captureVisionFromDevice(facing: "rear" | "front" = "rear"): Promise<{ ok: boolean; jpeg?: Buffer; error?: string }> {
  const res = await invokeDeviceSkillWithResult("r1.camera_capture", { facing }, 12_000);
  if (!res.ok || !res.payload) {
    return { ok: false, error: res.error || "camera_capture_failed" };
  }
  const b64 =
    typeof res.payload.jpeg_b64 === "string"
      ? res.payload.jpeg_b64
      : typeof res.payload.image_b64 === "string"
        ? res.payload.image_b64
        : "";
  if (!b64) return { ok: false, error: "empty_camera_frame" };
  return { ok: true, jpeg: Buffer.from(b64, "base64") };
}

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

/** "live" needs the Gemini Live API; without a Gemini key it falls back to "gemini". */
function usableEngine(e: EngineChoice): EngineChoice {
  return e === "live" && !(provider instanceof GeminiProvider) ? "gemini" : e;
}
activeEngine = usableEngine(activeEngine);

// Asynchronous semantic embedding indexer for Vault 2.0 hybrid search
if (provider instanceof GeminiProvider) {
  vault.setNoteMutationHook((note) => {
    egress.record("Google (embeddings)", { textChars: note.title.length + note.body.length });
    void provider
      .embedText(`${note.title}\n${note.tags.join(" ")}\n${note.body}`) // counted below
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

// Proactive Jarvis Life-OS pulse scheduler (5-min tick, quiet hours 22:30-07:00, morning/afternoon/streak/evening/focus)
const proactivePulse = new ProactivePulseScheduler({
  lifeOs,
  timeZone: USER_TZ,
  sourceName: muse.museName || "Jarvis",
  buildBriefing: (reason, now) =>
    buildPersonalBriefing({
      vault,
      lifeOs,
      museName: muse.museName || "Jarvis",
      museConnected: muse.connected,
      macBridgeOnline: isBridgeOnline(),
      timeZone: USER_TZ,
      reason,
      now,
    }),
  generateDailyDigest: (day) => generateDailyDigest(day),
  onPush: (payload) => {
    deliverOrQueueProactivePush({
      id: payload.id,
      source: payload.source,
      title: payload.title,
      body: payload.body,
      emotion: payload.emotion,
      speak: payload.speak,
      spokenText: payload.spokenText,
      prop: payload.prop,
    });
  },
  onHudUpdate: (insight) => {
    pushHudState(insight);
  },
});
proactivePulse.start();

function pushHudState(overrideInsight?: HudInsight | null): void {
  try {
    const brief = buildPersonalBriefing({
      vault,
      lifeOs,
      museName: muse.museName || "Jarvis",
      museConnected: muse.connected,
      macBridgeOnline: isBridgeOnline(),
      timeZone: USER_TZ,
    });
    const snap = lifeOs.buildHudSnapshot({
      jobs: vault.listJobs(20),
      insight: overrideInsight !== undefined ? overrideInsight : proactivePulse.getLatestInsight(),
      briefingSummary: brief.body,
    });
    sendDevice(snap);
  } catch (err) {
    console.warn(`[hud] pushHudState failed: ${(err as Error).message}`);
  }
}

const toolRegistry = new ToolRegistry({
  vault,
  lifeOs,
  mcp,
  listWorkers: () => bridgeWorkers,
  enqueueAgentJob: (prompt, worker, workspace) => enqueueAgentJob(prompt, worker, workspace, undefined, "LLM tool"),
  webSearchFn:
    provider instanceof GeminiProvider
      ? (q) => {
          egress.record("Google Search", { textChars: q.length });
          return provider.webSearch(q);
        }
      : undefined,
  onFetchHost: (host) => egress.record("Web pages", { host }),
  embedTextFn: provider instanceof GeminiProvider ? (t) => embedCounted(t) : undefined,
  dailyDigestFn: (d) => generateDailyDigest(d),
  setTimerFn: (label, durationSec) => setTrackedTimer(label, durationSec),
  cancelTimerFn: (id) => cancelTrackedTimer(id),
  captureVisionFn: (facing) => captureVisionFromDevice(facing),
  onHudMutated: () => pushHudState(),
});

const museGuard = new MuseCommandGuard(path.join(MUSE_STATE_DIR, "guard-ledger.jsonl"));
// Counts of what left for outside services today (the R1's Privacy page).
const egress = new EgressLedger(path.join(MUSE_STATE_DIR, "egress-today.json"), () => localDateKey());
// Where the user is (R1 GPS -> Wi-Fi/cell lookup -> home); LOCATION_SHARING caps what leaves.
const locationSvc = new LocationService(locationConfigFromEnv(process.env), {
  onEgress: (provider, host, textChars) => egress.record(provider, { host, textChars }),
});
const TTS_EGRESS_LABEL = process.env.ELEVENLABS_API_KEY ? "ElevenLabs (voice)" : "Google (voice)";
/** Every TTS request sends the reply text to the voice provider. */
function synthesizeCounted(text: string) {
  if (provider instanceof GeminiProvider) egress.record(TTS_EGRESS_LABEL, { textChars: text.length });
  return provider.synthesize(text);
}
/** Embeddings send note or query text to Google. */
function embedCounted(text: string) {
  egress.record("Google (embeddings)", { textChars: text.length });
  return (provider as GeminiProvider).embedText(text);
}
/** Text that goes along with a question as context: matching vault notes, the profile, recent turns. */
function contextChars(vaultContext: Array<{ title: string; body: string }>, profile: string, history: Array<{ text: string }>): number {
  return (
    vaultContext.reduce((n, v) => n + v.title.length + v.body.length, 0) +
    profile.length +
    history.reduce((n, h) => n + h.text.length, 0)
  );
}
const pcmSeconds = (bytes: number, sampleRate: number) => bytes / (2 * Math.max(1, sampleRate));

let latestTelemetry: (DeviceTelemetry & { updated_at: string }) | null = null;

interface PendingConfirm {
  resolve: (approved: boolean) => void;
  requirePin: boolean;
  timer: NodeJS.Timeout;
}
const pendingCmdConfirms = new Map<string, PendingConfirm>();

interface PendingSkillCall {
  resolve: (res: { ok: boolean; payload?: Record<string, unknown>; error?: string }) => void;
  timer: NodeJS.Timeout;
}
const pendingSkillCalls = new Map<string, PendingSkillCall>();

function requestDeviceConfirmation(
  command: string,
  summary: string,
  detail: string,
  requirePin: boolean,
  timeoutMs = 30_000
): Promise<boolean> {
  if (!deviceWs || deviceWs.readyState !== WebSocket.OPEN) {
    return Promise.resolve(false);
  }
  const confirmId = `cfm_${crypto.randomBytes(5).toString("hex")}`;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingCmdConfirms.delete(confirmId);
      resolve(false);
    }, timeoutMs);
    pendingCmdConfirms.set(confirmId, {
      resolve: (ok) => {
        clearTimeout(timer);
        resolve(ok);
      },
      requirePin,
      timer,
    });
    sendDevice({
      type: "muse_cmd_confirm",
      prompt: { confirm_id: confirmId, command, summary, detail, require_pin: requirePin },
    });
  });
}

function invokeDeviceSkillWithResult(
  skill: string,
  params: Record<string, unknown>,
  timeoutMs = 20_000
): Promise<{ ok: boolean; payload?: Record<string, unknown>; error?: string }> {
  if (!deviceWs || deviceWs.readyState !== WebSocket.OPEN) {
    return Promise.resolve({ ok: false, error: "R1 device is offline" });
  }
  const callId = `sk_${crypto.randomBytes(5).toString("hex")}`;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      pendingSkillCalls.delete(callId);
      resolve({ ok: false, error: "R1 device did not respond in time" });
    }, timeoutMs);
    pendingSkillCalls.set(callId, {
      resolve: (res) => {
        clearTimeout(timer);
        resolve(res);
      },
      timer,
    });
    sendDevice({ type: "r1_skill_invoke", call_id: callId, skill, params });
  });
}

/**
 * Device-side GPS gets this long before it falls back to its last fix and Wi-Fi/cell hints.
 * With A-GPS (SUPL) a fix under open sky takes a few seconds; a warm start without it can
 * need 20-30 s, and on cellular-only there is often no Wi-Fi to fall back on.
 */
const DEVICE_FIX_TIMEOUT_MS = 30_000;
let locationInFlight: Promise<ResolvedLocation | null> | null = null;

/**
 * Ask the R1 where it is and resolve that to one location. Concurrent callers
 * share one device query. Devices that don't announce caps:["location"]
 * (older launchers) are not asked; the home location still applies.
 */
function refreshLocation(): Promise<ResolvedLocation | null> {
  if (locationSvc.sharing === "off") return Promise.resolve(null);
  if (locationInFlight) return locationInFlight;
  locationSvc.markAttempt();
  locationInFlight = (async () => {
    const canAsk = Boolean(deviceWs && deviceWs.readyState === WebSocket.OPEN && socketHas(deviceWs, "location"));
    const res = canAsk
      ? await invokeDeviceSkillWithResult("r1.location", { fix_timeout_ms: DEVICE_FIX_TIMEOUT_MS }, DEVICE_FIX_TIMEOUT_MS + 8_000)
      : { ok: false as const, error: "device does not report location" };
    if (!res.ok && canAsk) console.warn(`[location] device query failed: ${res.error ?? "unknown"}`);
    const startedAt = Date.now();
    const loc = await locationSvc.resolve(res.ok ? parseDeviceLocationReport(res.payload) : {});
    // Source and accuracy only: coordinates and place names stay out of the logs.
    console.log(
      loc
        ? `[location] resolved from ${loc.source}, ~${loc.accuracy_m} m (${Date.now() - startedAt} ms after the R1 answered)`
        : "[location] nothing resolved: no GPS fix, no Wi-Fi/cell match, no home location"
    );
    return loc;
  })()
    .catch((err) => {
      console.warn(`[location] resolve failed: ${String(err)}`);
      return locationSvc.current();
    })
    .finally(() => {
      locationInFlight = null;
    });
  return locationInFlight;
}

/**
 * For a location question to Edison: the R1's city-level location, to put in
 * front of the message. Edison tends to answer "I can't see the location" from
 * chat history instead of calling r1.location, so the answer rides along.
 * Waits at most a few seconds for a first reading; otherwise uses the cache.
 */
async function museLocationPrefix(transcript: string): Promise<string> {
  if (locationSvc.sharing === "off" || !asksAboutLocation(transcript)) return "";
  const cached = locationSvc.current();
  if (!cached || cached.source === "home") {
    await Promise.race([refreshLocation(), new Promise((r) => setTimeout(r, 6_000))]);
  } else {
    maybeRefreshLocationInBackground();
  }
  const line = locationSvc.museContextLine();
  console.log(line ? "[location] attached city-level location to Edison request" : "[location] location question, but no location known yet");
  return line;
}

/** Keep the cached location warm without ever blocking a turn on it. */
function maybeRefreshLocationInBackground(): void {
  if (locationSvc.shouldRefresh()) void refreshLocation();
}

// Wire bidirectional Meta Muse device skills, CommandGuard, option pickers & avatar sync
muse.setRuntimeHooks({
  onStatusChange: () => {
    sendWelcome();
  },
  onUnpaired: (reason) => {
    console.warn(`[gateway] Muse unpaired (${reason})`);
    sendWelcome();
  },
  onOptionPrompt: (prompt) => {
    sendDevice({ type: "muse_option_prompt", prompt });
  },
  onAvatarUpdated: (info) => {
    sendDevice({
      type: "muse_avatar_updated",
      etag: info.etag,
      bg_hex: info.bg_hex,
      has_pixel: info.has_pixel,
    });
  },
  onChatHistory: (messages) => {
    sendDevice({ type: "muse_history_batch", messages });
  },
  onSideChatChanged: () => {
    sendWelcome();
  },
  onProactiveMessage: (msg) => {
    const body = (msg.reply || "").trim().slice(0, 2400);
    if (!body) return;
    const source = (msg.museName || "Muse").slice(0, 32);
    const title = msg.title || inferProactiveTitle(source, body);
    const emotion = msg.title ? "focused" : inferEmotionFromText(body);
    deliverOrQueueProactivePush({
      id: msg.id,
      source,
      title,
      body,
      emotion,
      speak: Boolean(msg.speak),
      spokenText: msg.spoken,
    });
  },
  onCommandInvoke: async (name, params) => {
    if (name === "r1.location") {
      // Normalize before the guard: only a precise request that LOCATION_SHARING allows needs the owner's OK.
      params = { ...params, precision: params.precision === "precise" && locationSvc.sharing === "precise" ? "precise" : "city" };
    }
    const decision = museGuard.evaluate(name, params);
    if (decision.action === "block") {
      museGuard.record(name, params, decision);
      return { ok: false, error: { code: "unsupported", message: `guard: block: ${decision.reason}` } };
    }
    if (decision.action === "confirm" && name === "agents.dispatch") {
      // The launch gate below shows the full prompt on the R1 and needs the PIN;
      // the generic confirm overlay would only show a one-line label.
      const recorded = museGuard.record(name, params, decision, "deferred_to_r1_launch_gate");
      if (!recorded) {
        return { ok: false, error: { code: "failed", message: "guard: audit ledger write failed (fail-closed)" } };
      }
    } else if (decision.action === "confirm") {
      const detail =
        name === "r1.camera_capture"
          ? String(params.reason || `Take a ${params.facing === "front" ? "front" : "rear"} camera photo for ${muse.museName}`).slice(0, 300)
          : name === "r1.camera_gaze"
            ? `Rotate R1 camera gaze (${params.preset ? String(params.preset) : `${String(params.angle ?? "")}°`})`
            : name === "agents.dispatch"
              ? String(params.prompt || "Run local Mac agent job").slice(0, 140)
              : name === "r1.location"
                ? `Share your exact location with ${muse.museName}${params.reason ? `: ${String(params.reason).slice(0, 200)}` : ""}`
                : decision.reason;
      const approved = await requestDeviceConfirmation(name, decision.reason, detail, decision.requirePin, 35_000);
      const recorded = museGuard.record(name, params, decision, approved ? "r1_owner" : "denied_or_timeout");
      if (!recorded) {
        return { ok: false, error: { code: "failed", message: "guard: audit ledger write failed (fail-closed)" } };
      }
      if (!approved) {
        return { ok: false, error: { code: "unsupported", message: `Owner did not approve ${name} on the Rabbit R1` } };
      }
    } else {
      const recorded = museGuard.record(name, params, decision);
      if (!recorded) {
        return { ok: false, error: { code: "failed", message: "guard: audit ledger write failed (fail-closed)" } };
      }
    }

    if (name === "r1.location") {
      if (locationSvc.sharing === "off") {
        return { ok: false, error: { code: "unsupported", message: "Location sharing is turned off on this R1 (LOCATION_SHARING=off)" } };
      }
      const cached = locationSvc.current();
      const fresh = cached && cached.source !== "home" && Date.now() - Date.parse(cached.fixed_at) < 2 * 60_000;
      const loc = fresh ? cached : await refreshLocation();
      if (!loc) {
        return {
          ok: false,
          error: { code: "failed", message: "Location unavailable: no GPS fix, no Wi-Fi/cell match, and no home location configured" },
        };
      }
      const view = locationSvc.view(loc, params.precision === "precise" ? "precise" : "city");
      egress.record(`Muse (Meta) · ${muse.museName || "Muse"}`, { textChars: JSON.stringify(view).length });
      return { ok: true, payload: { ...view } };
    }
    if (name === "device.health") {
      return {
        ok: true,
        payload: {
          device_online: Boolean(deviceWs && deviceWs.readyState === WebSocket.OPEN),
          telemetry: latestTelemetry,
          gateway_uptime_s: Math.round(process.uptime()),
          mac_bridge_online: isBridgeOnline(),
          mac_bridge_host: bridgeHostname || null,
          active_engine: activeEngine,
          muse_voice_mode: museVoiceMode,
          muse_input_mode: museInputMode,
          vault_notes: vault.recentNotes(1000).length,
        },
      };
    }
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
    if (name === "r1.set_emotion") {
      const emotion: EdisonEmotion = normalizeEmotion(String(params.emotion || "")) || "neutral";
      sendDevice({ type: "turn_emotion", turn_id: "", emotion });
      return { ok: true, payload: { emotion, device_online: Boolean(deviceWs) } };
    }
    if (name === "r1.set_volume") {
      const pct = Math.max(0, Math.min(100, Math.round(Number(params.percent ?? 50))));
      sendDevice({
        type: "r1_skill_invoke",
        call_id: `sk_${crypto.randomBytes(4).toString("hex")}`,
        skill: "r1.set_volume",
        params: { percent: pct },
      });
      return { ok: true, payload: { percent: pct, device_online: Boolean(deviceWs) } };
    }
    if (name === "r1.camera_gaze") {
      const GAZE_PRESETS: Record<string, number> = {
        front: 0,
        desk_eye: 28,
        park: 90,
        desk_down: 155,
        rear: 180,
      };
      const preset = typeof params.preset === "string" ? params.preset.trim().toLowerCase() : "";
      const rawAngle = preset && preset in GAZE_PRESETS ? GAZE_PRESETS[preset] : Number(params.angle ?? 90);
      const angle = Number.isFinite(rawAngle) ? Math.max(0, Math.min(180, Math.round(rawAngle))) : 90;
      sendDevice({
        type: "r1_skill_invoke",
        call_id: `sk_${crypto.randomBytes(4).toString("hex")}`,
        skill: "r1.camera_gaze",
        params: { angle },
      });
      return { ok: true, payload: { angle, preset: preset || undefined, device_online: Boolean(deviceWs) } };
    }
    if (name === "r1.speak") {
      const text = String(params.text || "").trim().slice(0, 600);
      if (!text) return { ok: false, error: { code: "invalid_params", message: "text is required" } };
      const emotion: EdisonEmotion = normalizeEmotion(String(params.emotion || "")) || inferEmotionFromText(text);
      sendDevice({ type: "turn_emotion", turn_id: "", emotion });
      if (deviceWs && deviceWs.readyState === WebSocket.OPEN && activeTurns.size === 0) {
        void streamTtsReplay(`spk_${crypto.randomBytes(4).toString("hex")}`, text);
        return { ok: true, payload: { spoken: true, chars: text.length } };
      }
      return { ok: true, payload: { spoken: false, reason: "device_busy_or_offline" } };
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
      const rawSecs = Number(params.duration_seconds);
      if (!Number.isFinite(rawSecs) || rawSecs <= 0) {
        return { ok: false, error: { code: "invalid_params", message: "duration_seconds required" } };
      }
      const secs = Math.max(1, Math.min(86400, Math.round(rawSecs)));
      const t = setTrackedTimer(label, secs);
      return { ok: true, payload: { id: t.id, label: t.label, duration_seconds: t.duration_sec } };
    }
    if (name === "r1.cancel_timer") {
      const id = typeof params.id === "string" && params.id.trim() ? params.id.trim() : undefined;
      cancelTrackedTimer(id);
      return { ok: true, payload: { cancelled: true, id: id || "all" } };
    }
    if (name === "display.show_image") {
      const mediaId = String(params._cached_media_id || "");
      if (!mediaId) return { ok: false, error: { code: "failed", message: "Image not cached from VM" } };
      const durationMs = Math.max(1000, Math.min(60_000, Math.round(Number(params.duration_ms || 12_000))));
      const caption = typeof params.caption === "string" ? params.caption.slice(0, 120) : undefined;
      sendDevice({
        type: "muse_show_image",
        id: mediaId,
        url: `/api/muse/media/${encodeURIComponent(mediaId)}`,
        caption,
        duration_ms: durationMs,
      });
      return { ok: true, payload: { shown: Boolean(deviceWs), media_id: mediaId, duration_ms: durationMs } };
    }
    if (name === "r1.camera_capture") {
      const facing = params.facing === "front" ? "front" : "rear";
      const cap = await invokeDeviceSkillWithResult("r1.camera_capture", { facing }, 25_000);
      if (!cap.ok || !cap.payload?.jpeg_b64) {
        return { ok: false, error: { code: "failed", message: cap.error || "Camera capture failed on R1" } };
      }
      return {
        ok: true,
        payload: {
          facing,
          _upload_jpeg_b64: String(cap.payload.jpeg_b64),
        },
      };
    }
    if (name === "vault.search") {
      const query = String(params.query || "").trim();
      const limit = Math.max(1, Math.min(10, Number(params.limit || 5)));
      const qEmb = query && provider instanceof GeminiProvider ? await embedCounted(query) : null;
      // Only folders the owner shares with Muse; over-fetch so filtering still fills the limit.
      const notes = vault
        .hybridSearch(query, qEmb?.values ?? null, limit * 4)
        .filter((n) => museVaultScope.allows(n.folder))
        .slice(0, limit)
        .map((n) => ({
        id: n.id,
        rel_path: n.relPath,
        folder: n.folder,
        title: n.title,
        body: n.body.slice(0, 400),
      }));
      egress.record(`Muse (Meta) · ${muse.museName || "Muse"}`, {
        textChars: notes.reduce((sum, n) => sum + n.title.length + n.body.length, 0),
      });
      return { ok: true, payload: { count: notes.length, notes } };
    }
    if (name === "vault.read") {
      const key = String(params.id_or_title || "").trim();
      if (!key) return { ok: false, error: { code: "invalid_params", message: "id_or_title required" } };
      const byId = vault.getNote(key);
      const found = byId && museVaultScope.allows(byId.folder)
        ? byId
        : vault.search(key, 10).find((n) => museVaultScope.allows(n.folder));
      // A note in a folder Muse may not read looks the same as a missing one.
      if (!found) return { ok: false, error: { code: "failed", message: `Note not found: ${key}` } };
      egress.record(`Muse (Meta) · ${muse.museName || "Muse"}`, { textChars: Math.min(found.body.length, 6000) });
      return {
        ok: true,
        payload: {
          id: found.id,
          rel_path: found.relPath,
          folder: found.folder,
          title: found.title,
          tags: found.tags,
          body: found.body.slice(0, 6000),
        },
      };
    }
    if (name === "vault.save") {
      const title = String(params.title || "").trim();
      const body = String(params.body || "").trim();
      if (!title || !body) return { ok: false, error: { code: "invalid_params", message: "title and body required" } };
      const f =
        params.folder === "lists" || params.folder === "memory" || params.folder === "vision"
          ? params.folder
          : "memos";
      const tags = Array.isArray(params.tags) ? params.tags.map(String) : ["muse"];
      const note = vault.saveNote({ folder: f as VaultFolder, title, body, tags, sourceMode: "memo" });
      pushHudState();
      return { ok: true, payload: { id: note.id, rel_path: note.relPath, title: note.title } };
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
      pushHudState();
      return { ok: true, payload: { id: note.id, rel_path: note.relPath, title: note.title } };
    }
    if (name === "vault.daily_digest") {
      const dateStr = typeof params.date === "string" ? params.date.trim() : undefined;
      const note = await generateDailyDigest(dateStr);
      // The digest note rolls up every folder; Muse gets a roll-up of only the folders it may read.
      const day = dateStr && /^\d{4}-\d{2}-\d{2}$/.test(dateStr) ? dateStr : localDateKey();
      const shared = vault.notesForDate(day).filter((n) => n.folder !== "daily" && museVaultScope.allows(n.folder));
      const body = shared.length
        ? `## Captures you share with Muse (${shared.length})\n\n${shared
            .map((n) => `- **${n.title}** (${n.folder}): ${n.body.slice(0, 160)}`)
            .join("\n")}`
        : `Nothing from the folders shared with Muse (${museVaultScope.describe()}) on ${day}.`;
      egress.record(`Muse (Meta) · ${muse.museName || "Muse"}`, { textChars: Math.min(body.length, 4000) });
      // No id or path: the stored digest covers every folder, so Muse must not be pointed at it.
      return { ok: true, payload: { title: note.title, body: body.slice(0, 4000) } };
    }
    if (name === "vault.profile_remember") {
      const fact = String(params.fact || "").trim();
      if (!fact) return { ok: false, error: { code: "invalid_params", message: "fact required" } };
      const r = lifeOs.remember({ content: fact, category: "fact" });
      pushHudState();
      return { ok: true, payload: { path: "memory/profile.md", added: r.added, memory_id: r.memory.id } };
    }
    if (name === "agents.dispatch") {
      const prompt = String(params.prompt || "").trim();
      if (!prompt) return { ok: false, error: { code: "invalid_params", message: "prompt required" } };
      const worker = typeof params.worker === "string" && params.worker.trim() ? params.worker.trim() : "default";
      const workspace = typeof params.workspace === "string" && params.workspace.trim() ? params.workspace.trim() : undefined;
      const job = enqueueAgentJob(prompt, worker, workspace, undefined, muse.museName || "Muse");
      museDispatchedJobs.add(job.job_id);
      return {
        ok: true,
        payload: {
          job_id: job.job_id,
          status: job.status,
          note: "Held until the owner approves it with the PIN on the Rabbit R1.",
          mac_bridge_online: isBridgeOnline(),
          summary: job.summary,
        },
      };
    }
    if (name === "agents.status") {
      const jobId = String(params.job_id || "").trim();
      const job = vault.getJob(jobId);
      if (!job) return { ok: false, error: { code: "failed", message: `Job not found: ${jobId}` } };
      return {
        ok: true,
        payload: {
          job_id: job.job_id,
          status: job.status,
          ...(museSeesJobOutput(job.job_id)
            ? { summary: job.summary, result_full: job.result_full?.slice(0, 4000) }
            : { output: "not shared with Muse" }),
          updated_at: job.updated_at,
        },
      };
    }
    if (name === "agents.list") {
      const limit = Math.max(1, Math.min(15, Number(params.limit || 5)));
      const jobs = vault.listJobs(limit).map((j) => ({
        job_id: j.job_id,
        status: j.status,
        worker: j.worker,
        ...(museSeesJobOutput(j.job_id) ? { summary: j.summary } : {}),
        updated_at: j.updated_at,
      }));
      return { ok: true, payload: { mac_bridge_online: isBridgeOnline(), jobs } };
    }
    return { ok: false, error: { code: "unknown_skill", message: `Unsupported command: ${name}` } };
  },
});

// ---- Active connections & turn buffers -------------------------------------

let deviceWs: WebSocket | null = null;
let bridgeWs: WebSocket | null = null;
let bridgeLastSeen = 0;
let bridgeHostname = "";
let bridgeWorkspaces: string[] = [];
let bridgeWorkers: string[] = [];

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
  /** Date.now() when the turn was registered; used to drop stuck turns. */
  startedAt?: number;
  audioBytes?: number;
  audioCapped?: boolean;
  /** Set when this ASK turn runs over the Gemini Live API (engine "live"). */
  live?: GeminiLiveTurn;
  liveSeq?: number;
  liveFirstAudioAt?: number;
  /** What the user and the model said so far (kept for replies that end early). */
  liveUserText?: string;
  liveReplyText?: string;
  liveSystemChars?: number;
  liveCounted?: boolean;
  /** turn_end already handled (a duplicate must not send a second card). */
  finishing?: boolean;
  whisper?: boolean;
  replyTo?: ReplyToContext;
}

const activeTurns = new Map<string, ActiveTurn>();

// ~2 minutes of 16 kHz PCM16 mono. Anything beyond is dropped, not buffered.
const MAX_TURN_AUDIO_BYTES = 16_000 * 2 * 120;
// A turn still registered after this is stuck (e.g. turn_end never arrived).
// r1.speak and spoken pushes wait for activeTurns to be empty, so a leaked turn
// used to silence them until restart.
const STUCK_TURN_MS = 5 * 60_000;

function cancelAndDropTurn(turn: ActiveTurn, why: string): void {
  turn.cancelled = true;
  if (turn.live) {
    turn.live.cancel();
    countLiveEgress(turn);
  }
  if (turn.museRequestId) {
    try {
      muse.cancelRequest(turn.museRequestId);
    } catch {}
  }
  activeTurns.delete(turn.turnId);
  console.log(`[gateway] dropped turn ${turn.turnId}: ${why}`);
}

setInterval(() => {
  const now = Date.now();
  for (const turn of [...activeTurns.values()]) {
    if (turn.startedAt !== undefined && now - turn.startedAt > STUCK_TURN_MS) {
      cancelAndDropTurn(turn, "stuck for more than 5 minutes");
    }
  }
}, 30_000).unref();

// PIN brute-force rate-limiting (5 failed attempts -> 5-minute lockout)
const PIN_MAX_FAILS = 5;
const PIN_LOCKOUT_MS = 5 * 60_000;
let pinFailCount = 0;
let pinLockedUntilMs = 0;


/**
 * One PIN check with one lockout counter for every approval path (R1 job
 * approvals, Muse confirms, the web UI). Returns null when the PIN is right,
 * otherwise an error code to send back.
 */
function checkApprovalPin(pin: unknown): string | null {
  const nowMs = Date.now();
  if (pinLockedUntilMs > nowMs) {
    return `pin_locked_${Math.ceil((pinLockedUntilMs - nowMs) / 1000)}s`;
  }
  if (!timingSafeEqualStr(String(pin ?? "").trim(), APPROVAL_PIN)) {
    pinFailCount++;
    if (pinFailCount >= PIN_MAX_FAILS) {
      pinLockedUntilMs = nowMs + PIN_LOCKOUT_MS;
      pinFailCount = 0;
      console.warn("[SECURITY] PIN approval gate locked for 5 minutes after 5 failed attempts");
      return "pin_locked_300s";
    }
    return "invalid_pin";
  }
  pinFailCount = 0;
  pinLockedUntilMs = 0;
  return null;
}

const pushQueue = new PushQueue({
  file: path.join(MUSE_STATE_DIR, "pending_pushes.json"),
  device: () => deviceWs,
  confirms: (ws) => socketHas(ws, "push_ack"),
  send: (item) =>
    sendDevice({
      type: "proactive_push",
      id: item.id,
      source: item.source,
      title: item.title,
      body: item.body,
      emotion: item.emotion,
      ...(item.prop ? { prop: item.prop } : {}),
      ...(item.job_id ? { job_id: item.job_id } : {}),
    }),
});

/** Sends or queues a push; a spoken push is also read aloud if nothing else is talking. */
function deliverOrQueueProactivePush(item: ProactivePush): boolean {
  const delivered = pushQueue.deliverOrQueue(item);
  const spoken = item.spokenText || item.body;
  if (delivered && item.speak && spoken && activeTurns.size === 0) {
    void streamTtsReplay(`push_${item.id}`, spoken);
  }
  return delivered;
}

// Capabilities each device socket announced in hello (push_ack, bin_tts, ...).
const socketCaps = new WeakMap<WebSocket, Set<string>>();

// Builds that announce caps:["bin_tts"] get TTS audio as binary frames (frames.ts) instead of
// base64 JSON: a third fewer bytes, no encode/decode on the device. The final marker stays JSON.
function sendTtsAudio(turnId: string, seq: number, pcm16: Buffer, sampleRate: number): void {
  if (deviceWs && socketHas(deviceWs, "bin_tts")) {
    const payload = encodeTtsPayload(turnId, seq, sampleRate, pcm16);
    if (payload) {
      sendDeviceBinary(FRAME_TTS_DOWN, payload);
      return;
    }
  }
  sendDevice({ type: "tts_chunk", turn_id: turnId, seq, pcm_b64: pcm16.toString("base64"), sample_rate: sampleRate });
}

function appendTurnAudio(t: ActiveTurn, chunk: Buffer): void {
  const total = (t.audioBytes ?? 0) + chunk.length;
  if (total > MAX_TURN_AUDIO_BYTES) {
    if (!t.audioCapped) {
      t.audioCapped = true;
      console.warn(`[gateway] turn ${t.turnId}: audio over ${MAX_TURN_AUDIO_BYTES} bytes, ignoring the rest`);
    }
    return;
  }
  t.audioBytes = total;
  t.audioChunks.push(chunk); // kept for the fallback path too
  t.live?.pushAudio(chunk);
}

/** TTS requests in flight per reply (prefetch). Lower to 1 on plans with a concurrency limit of 1. */
const TTS_MAX_CONCURRENT = Math.max(1, Number(process.env.TTS_MAX_CONCURRENT || 2));

/** Last measured voice latency: gateway turn_end -> first audio out, and the R1's own release -> first audio. */
const voiceStats: { server_first_audio_ms: number | null; device_release_to_audio_ms: number | null } = {
  server_first_audio_ms: null,
  device_release_to_audio_ms: null,
};

function socketHas(ws: WebSocket, cap: string): boolean {
  return socketCaps.get(ws)?.has(cap) ?? false;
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
  pushHudState();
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

/**
 * Every agent job runs code on the owner's Mac, and its prompt can come from an
 * LLM turn that just read untrusted web text. So no job is dispatched until the
 * owner approves the full prompt with the PIN on the R1, whatever queued it
 * (LLM tool, Muse, HTTP, retry, follow-up). The bridge's own risky-action check
 * still applies on top while the job runs.
 */
function enqueueAgentJob(
  prompt: string,
  worker = "default",
  workspace?: string,
  parentJobId?: string,
  origin = "gateway"
): AgentJob {
  const now = new Date().toISOString();
  const jobId = `job_${crypto.randomBytes(4).toString("hex")}`;
  const job: AgentJob = {
    job_id: jobId,
    prompt,
    worker,
    workspace,
    parent_job_id: parentJobId,
    status: "awaiting_approval",
    summary: `Waiting for your PIN on the R1 before it runs (from ${origin})`,
    created_at: now,
    updated_at: now,
    approval: {
      approval_id: `launch_${crypto.randomBytes(6).toString("hex")}`,
      action: `Run agent job (from ${origin})`,
      detail: prompt,
      requested_at: now,
      kind: "launch",
    },
    question: null,
  };
  vault.upsertJob(job);
  console.log(`[agents] ${jobId} from ${origin} held for R1 PIN approval`);
  broadcastAgentState();
  sendDevice({
    type: "r1_skill_invoke",
    call_id: `apr_buzz_${job.approval!.approval_id}`,
    skill: "r1.buzz",
    params: { pattern: "double" },
  });
  return job;
}

interface HistoryEntry {
  ts: string;
  kind: "muse_command" | "agent_job";
  title: string;
  outcome: string;
  detail?: string;
}

/**
 * Recent decisions for the R1's History page: Muse commands from the
 * hash-chained guard ledger (allowed, confirmed, blocked) and agent jobs
 * with how they ended. Newest first.
 */
function approvalHistory(limit: number): HistoryEntry[] {
  const entries: HistoryEntry[] = [];
  try {
    const lines = fs.readFileSync(path.join(MUSE_STATE_DIR, "guard-ledger.jsonl"), "utf8").trim().split("\n").slice(-limit);
    for (const line of lines) {
      try {
        const row = JSON.parse(line) as { ts: string; command: string; action: string; approved_by?: string; reason?: string };
        const outcome =
          row.action === "block" ? "blocked" : row.approved_by ? row.approved_by.replace(/_/g, " ") : row.action === "allow" ? "allowed" : row.action;
        entries.push({ ts: row.ts, kind: "muse_command", title: row.command, outcome, detail: row.reason });
      } catch {}
    }
  } catch {}
  for (const job of vault.listJobs(limit)) {
    entries.push({
      ts: job.updated_at,
      kind: "agent_job",
      title: job.prompt.slice(0, 120),
      outcome: job.status.replace(/_/g, " "),
      detail: job.summary,
    });
  }
  return entries.sort((a, b) => (a.ts < b.ts ? 1 : -1)).slice(0, limit);
}

/** Owner approved a held job: queue it and hand it to the bridge if online. */
function releaseApprovedJob(job: AgentJob, via: string): void {
  job.approval = null;
  job.status = "queued";
  job.summary = isBridgeOnline()
    ? `Approved ${via}; dispatching to Mac bridge…`
    : `Approved ${via}; queued on VPS (waiting for Mac bridge)`;
  job.updated_at = new Date().toISOString();
  vault.upsertJob(job);
  if (isBridgeOnline()) sendBridge({ type: "job_dispatch", job });
  broadcastAgentState();
}

function isLaunchApproval(job: AgentJob): boolean {
  return job.approval?.kind === "launch";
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

/**
 * Tell a connected R1 as soon as a new OTA is published. The R1 only learns about
 * updates from welcome (sent on connect), so before this a publish went unseen until
 * the next reconnect or a manual OTA CHECK. Polling (not fs.watch) also catches the
 * rename-into-place that a careful upload does.
 */
const OTA_WATCH_MS = Math.max(200, Number(process.env.OTA_WATCH_MS) || 5_000);
const otaKey = (m: OtaManifest | null) => (m ? `${m.versionCode}:${m.sha256}` : "");
let lastOtaKey = otaKey(readOtaManifest());
fs.watchFile(path.join(OTA_DIR, "latest.json"), { interval: OTA_WATCH_MS }, () => {
  const m = readOtaManifest();
  const key = otaKey(m);
  if (!m || key === lastOtaKey) return;
  lastOtaKey = key;
  console.log(`[ota] published ${m.versionName} (build ${m.versionCode}); telling the R1`);
  sendWelcome();
});

function sendWelcome(): void {
  sendDevice({
    type: "welcome",
    caps: ["bin_audio", "hud_v1"],
    server_time: new Date().toISOString(),
    provider: activeProviderLabel(),
    active_engine: activeEngine,
    available_engines: availableEngines(),
    active_persona: activePersona,
    mac_bridge_online: isBridgeOnline(),
    muse_paired: muse.isPaired(),
    muse_connected: muse.connected,
    muse_name: muse.museName || "Muse",
    muse_voice_mode: museVoiceMode,
    muse_input_mode: museInputMode,
    muse_session_id: muse.activeSessionId,
    muse_avatar_etag: muse.avatarEtag,
    muse_avatar_bg: muse.avatarBgHex,
    latest_ota: readOtaManifest(),
  });
}

// ---- Turn processor --------------------------------------------------------

// ---- Engine "live": ASK over the Gemini Live API ------------------------------
// Realtime speech in and out: about 0.6-0.7 s from end of speech to first audio
// (measured on the VPS), against 1.7-2.7 s for transcribe -> reason -> TTS. The
// model speaks in its own voice (GEMINI_LIVE_VOICE) and has no tools; anything it
// can't do (a photo, typed text, a failure before it speaks) uses the normal path.
const LIVE_MODEL = process.env.GEMINI_LIVE_MODEL || "gemini-4-live";
const LIVE_VOICE = process.env.GEMINI_LIVE_VOICE || process.env.GEMINI_TTS_VOICE || "Kore";
const LIVE_EGRESS_LABEL = "Google (Gemini Live)";

function formatReplyContext(replyTo?: ReplyToContext): string | undefined {
  if (!replyTo) return undefined;
  const source = replyTo.source || "Proactive";
  const title = replyTo.title || "Notification";
  const snippet = (replyTo.snippet || "").slice(0, 400);
  const jobSuffix = replyTo.job_id ? ` (job_id: ${replyTo.job_id})` : "";
  return `Context — user is replying directly to ${source} card "${title}": "${snippet}"${jobSuffix}`;
}

function liveSystemText(turn?: ActiveTurn): string {
  const history = session
    .getHistory()
    .slice(-6)
    .map((t) => `${t.role === "user" ? "User" : "You"}: ${t.text.slice(0, 300)}`)
    .join("\n");
  const profile = vault.getProfile().trim();
  const lifeCtx = lifeOs.getPromptContext(900);
  const replyCtx = formatReplyContext(turn?.replyTo);
  return [
    "You are Jarvis, the user's personal pocket AI on a Rabbit R1. You are speaking out loud: answer naturally and briefly, with no markdown or lists.",
    personaInstruction(activePersona),
    turn?.whisper
      ? "WHISPER MODE: The user is whispering quietly. Answer in 1 ultra-brief, calm, soft sentence (under 22 words), plain spoken words only."
      : "",
    `Current time: ${new Date().toLocaleString("en-US", { timeZone: USER_TZ })} (${USER_TZ}).`,
    locationSvc.promptLine(),
    profile ? `What you know about the user:\n${profile.slice(0, 1500)}` : "",
    lifeCtx ? `Current Life-OS snapshot:\n${lifeCtx}` : "",
    replyCtx ? `Context of the card/message the user is replying to:\n${replyCtx}` : "",
    history ? `Recent conversation:\n${history}` : "",
  ]
    .filter(Boolean)
    .join("\n\n");
}

function startLiveTurn(turn: ActiveTurn): void {
  if (!(provider instanceof GeminiProvider) || !process.env.GEMINI_API_KEY) return;
  turn.liveSeq = 0;
  const systemText = liveSystemText(turn);
  turn.liveSystemChars = systemText.length;
  const live = new GeminiLiveTurn({
    apiKey: process.env.GEMINI_API_KEY,
    model: LIVE_MODEL,
    voice: LIVE_VOICE,
    systemText,
    inputSampleRate: turn.sampleRate,
    onUserText: (t) => (turn.liveUserText = t),
    onReplyText: (t) => {
      const prev = turn.liveReplyText || "";
      turn.liveReplyText = t;
      // The Live voice has no sentence markers: send its transcript as it grows, so the R1
      // can caption the reply while it is spoken instead of only when the card arrives.
      // Only to builds that announce caps:["captions"]; older ones redraw HOME on every delta.
      if (turn.cancelled || t.length <= prev.length) return;
      if (!deviceWs || !socketHas(deviceWs, "captions")) return;
      sendDevice({
        type: "turn_delta",
        turn_id: turn.turnId,
        delta: t.startsWith(prev) ? t.slice(prev.length) : "",
        full_text: t.slice(0, 2400),
      });
    },
    onAudio: (pcm16, rate) => {
      if (turn.cancelled) return;
      if (!turn.liveFirstAudioAt) {
        turn.liveFirstAudioAt = Date.now();
        sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "speaking" });
      }
      sendTtsAudio(turn.turnId, turn.liveSeq!++, pcm16, rate);
    },
  });
  turn.live = live;
  live.start();
}

/** Privacy page: what went to Gemini Live for this turn, counted once whatever happened. */
function countLiveEgress(turn: ActiveTurn): void {
  if (turn.liveCounted || !turn.live) return;
  turn.liveCounted = true;
  egress.record(LIVE_EGRESS_LABEL, {
    audioSeconds: pcmSeconds(turn.audioBytes ?? 0, turn.sampleRate),
    textChars: (turn.liveSystemChars ?? 0) + (turn.liveReplyText?.length ?? 0),
  });
}

/** Finishes a Live turn; false means it failed before saying anything (use the normal path). */
async function finishLiveTurn(turn: ActiveTurn, turnEndAt: number): Promise<boolean> {
  const live = turn.live!;
  sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking" });
  live.end();
  try {
    try {
      const r = await live.done;
      if (!r.gotAudio) {
        console.warn(`[live] ${turn.turnId}: no audio from the model; using the normal pipeline`);
        return false;
      }
    } catch (err) {
      if (turn.cancelled) return true; // dropped (barge-in, disconnect): nothing more to send
      if (!turn.liveFirstAudioAt) {
        console.warn(`[live] ${turn.turnId}: ${(err as Error).message}; using the normal pipeline`);
        return false;
      }
      console.warn(`[live] ${turn.turnId}: ended early after speaking: ${(err as Error).message}`);
    }
    if (turn.cancelled) return true;
    const userText = (turn.liveUserText || "").trim();
    const replyText = (turn.liveReplyText || "").trim();
    sendDevice({ type: "tts_chunk", turn_id: turn.turnId, seq: turn.liveSeq ?? 0, pcm_b64: "", sample_rate: 24000, final: true });
    session.recordExchange("ask", userText, replyText);
    sendDevice({
      type: "card",
      id: `card_${crypto.randomBytes(4).toString("hex")}`,
      mode: turn.mode,
      title: userText ? userText.slice(0, 48) : "Edison",
      body: replyText || "(spoken reply)",
      created_at: new Date().toISOString(),
      meta: { engine: "Gemini Live" },
    });
    if (turn.liveFirstAudioAt) {
      voiceStats.server_first_audio_ms = turn.liveFirstAudioAt - turnEndAt;
      console.log(`[voice] ${turn.turnId} (ask, live): first audio ${turn.liveFirstAudioAt - turnEndAt} ms after turn_end`);
    }
    closeLiveTurn(turn, userText);
    return true;
  } catch (err) {
    // Unexpected, after the reply already played: close the turn rather than run it twice.
    console.error(`[live] ${turn.turnId}: ${(err as Error).message}`);
    closeLiveTurn(turn, turn.liveUserText || "");
    return true;
  } finally {
    countLiveEgress(turn);
  }
}

/** The device's turn ends; the gateway forgets it. */
function closeLiveTurn(turn: ActiveTurn, transcript: string): void {
  if (!turn.cancelled) sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "done", transcript });
  activeTurns.delete(turn.turnId);
}

async function finishTurn(turn: ActiveTurn, textOverride?: string): Promise<void> {
  const turnEndAt = Date.now();
  let firstAudioAt = 0;
  if (turn.live) {
    if (!textOverride && !turn.jpegImage && (await finishLiveTurn(turn, turnEndAt))) return;
    turn.live?.cancel(); // typed text, a photo, or Live failed before speaking: normal pipeline
    turn.live = undefined;
  }
  try {
    sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking" });

    const audioBuf = Buffer.concat(turn.audioChunks);
    let transcript = textOverride?.trim() || "";

    // Pure speech-to-text Live Transcribe mode: zero LLM reply, zero TTS audio.
    if (turn.mode === "transcribe") {
      if (!transcript && audioBuf.length > 0) {
        if (provider instanceof GeminiProvider) {
          egress.record("Google (speech-to-text)", { audioSeconds: pcmSeconds(audioBuf.length, turn.sampleRate) });
        }
        const stt = await provider.transcribe(audioBuf, turn.sampleRate);
        transcript = stt.transcript.trim();
      }
      if (turn.cancelled) return;
      if (transcript) {
        sendDevice({
          type: "card",
          id: `card_${crypto.randomBytes(4).toString("hex")}`,
          mode: "transcribe",
          title: "Live Transcript",
          body: transcript,
          created_at: new Date().toISOString(),
          meta: { engine: "Live Transcribe" },
        });
      }
      sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "done", transcript });
      return;
    }
    let useMuse = shouldUseMuse(turn.mode);
    if (activeEngine === "auto" && transcript) {
      useMuse =
        classifyAutoRoute({
          transcript,
          mode: turn.mode,
          activeEngine,
          musePaired: muse.isPaired(),
          museConnected: muse.connected,
          hasImage: Boolean(turn.jpegImage),
        }) === "muse_deep";
    }
    const useMuseNativeVoiceInput =
      useMuse &&
      museInputMode === "native_voice" &&
      !transcript &&
      audioBuf.length > 0 &&
      !turn.jpegImage &&
      audioBuf.length <= 1_900_000;
    const canDirectStream = !useMuse && typeof provider.reasonStream === "function";

    // Only run a separate STT round-trip when Muse needs text up front or provider doesn't stream audio
    if (!transcript && audioBuf.length > 0 && !canDirectStream && !useMuseNativeVoiceInput) {
      if (provider instanceof GeminiProvider) {
        egress.record("Google (speech-to-text)", { audioSeconds: pcmSeconds(audioBuf.length, turn.sampleRate) });
      }
      const stt = await provider.transcribe(audioBuf, turn.sampleRate);
      transcript = stt.transcript;
    }

    if (turn.cancelled) return;
    if (transcript) {
      sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "thinking", transcript });
      if (activeEngine === "auto") {
        useMuse =
          classifyAutoRoute({
            transcript,
            mode: turn.mode,
            activeEngine,
            musePaired: muse.isPaired(),
            museConnected: muse.connected,
            hasImage: Boolean(turn.jpegImage),
          }) === "muse_deep";
      }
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

    // Layer 1 — Instant Local Reflexes (<100ms, zero LLM round-trip)
    if (transcript && !turn.jpegImage && turn.mode !== "interp") {
      const reflex = matchInstantReflex(transcript, {
        timeZone: USER_TZ,
        lifeOs,
        telemetry: latestTelemetry,
        macBridgeOnline: isBridgeOnline(),
        setTimer: (label, secs) => setTrackedTimer(label, secs),
        cancelTimer: (id) => cancelTrackedTimer(id),
        buildBriefing: (reason) =>
          buildPersonalBriefing({
            vault,
            lifeOs,
            museName: muse.museName || "Jarvis",
            museConnected: muse.connected,
            macBridgeOnline: isBridgeOnline(),
            timeZone: USER_TZ,
            reason,
          }),
      });
      if (reflex) {
        sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion: reflex.emotion });
        sendDevice({
          type: "card",
          id: `card_${crypto.randomBytes(4).toString("hex")}`,
          mode: turn.mode,
          title: reflex.title,
          body: reflex.cardBody,
          created_at: new Date().toISOString(),
          meta: { engine: "Jarvis Reflex" },
        });
        if (reflex.hudMutated) pushHudState();
        await streamPlainTts(turn, reflex.spokenReply, transcript);
        session.recordExchange(turn.mode, transcript, reflex.spokenReply);
        if (!turn.cancelled) {
          sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "done", transcript });
        }
        return;
      }
    }

    // Zero-mode auto-vision trigger: snap a rear camera frame automatically when asked to look/read/scan
    if (
      !turn.jpegImage &&
      transcript &&
      VISION_TRIGGER_RE.test(transcript) &&
      deviceWs &&
      deviceWs.readyState === WebSocket.OPEN
    ) {
      sendDevice({ type: "tool_status", turn_id: turn.turnId, tool: "r1_capture_vision", label: "CAPTURING CAMERA…" });
      const cap = await captureVisionFromDevice("rear");
      if (cap.ok && cap.jpeg) {
        turn.jpegImage = cap.jpeg;
      }
    }

    const recentVisual = !turn.jpegImage ? session.getRecentVisual() : null;
    const history = session.getHistory();
    let result: LlmResult | undefined;
    let streamedTtsAlready = false;
    let ttsSeq = 0;
    let speakingSent = false;
    let lastSentenceIdx = -1;
    // Sentences synthesize ahead while earlier ones play (see TtsPipeline);
    // a failed sentence is logged and skipped.
    const ttsPipe = new TtsPipeline(
      (text) => synthesizeCounted(text),
      (chunk) => {
        if (!speakingSent) {
          speakingSent = true;
          sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "speaking", transcript });
        }
        if (
          typeof chunk.sentenceIndex === "number" &&
          chunk.sentenceIndex !== lastSentenceIdx &&
          chunk.sentenceText
        ) {
          lastSentenceIdx = chunk.sentenceIndex;
          sendDevice({
            type: "tts_sentence",
            turn_id: turn.turnId,
            index: chunk.sentenceIndex,
            text: chunk.sentenceText,
          });
        }
        if (!firstAudioAt) firstAudioAt = Date.now();
        sendTtsAudio(turn.turnId, ttsSeq++, chunk.pcm16, chunk.sampleRate);
      },
      () => turn.cancelled,
      TTS_MAX_CONCURRENT
    );

    const enqueueSentenceTts = (sentence: string) => {
      const clean = cleanSpokenText(sentence);
      if (!clean || turn.cancelled) return;
      streamedTtsAlready = true;
      ttsPipe.enqueue(clean);
    };

    if (useMuse) {
      const mp3DecoderRef: { current: Mp3ToPcm24kDecoder | null } = { current: null };
      let deltaBuf = "";
      const wantNativeVoice = museVoiceMode === "muse_native";

      const flushCompleteSentences = (forceAll = false) => {
        if (wantNativeVoice || turn.cancelled) return;
        if (forceAll) {
          const rest = deltaBuf.trim();
          deltaBuf = "";
          if (rest) enqueueSentenceTts(rest);
          return;
        }
        // Flush on sentence boundaries (. ! ? followed by space/newline) or newline breaks >= 18 chars
        while (true) {
          const match = deltaBuf.match(/^([\s\S]{18,}?(?:[.!?](?:["')\]]+|\*{1,2})?(?=\s|$)|\n))/);
          if (!match) break;
          const sentence = match[1].trim();
          deltaBuf = deltaBuf.slice(match[1].length);
          if (sentence) enqueueSentenceTts(sentence);
        }
      };

      let thinkingAckTimer: NodeJS.Timeout | null = setTimeout(() => {
        thinkingAckTimer = null;
        if (turn.cancelled) return;
        sendDevice({
          type: "thinking_ack",
          turn_id: turn.turnId,
          label: `${(muse.museName || "EDISON").toUpperCase()} · WORKING…`,
          heartbeat: true,
        });
      }, 650);
      thinkingAckTimer.unref();
      const clearThinkingAck = () => {
        if (thinkingAckTimer) {
          clearTimeout(thinkingAckTimer);
          thinkingAckTimer = null;
        }
      };

      try {
        const img = turn.jpegImage ?? recentVisual?.jpeg;
        const locationPrefix = await museLocationPrefix(transcript);
        egress.record(`Muse (Meta) · ${muse.museName || "Muse"}`, {
          audioSeconds: useMuseNativeVoiceInput ? pcmSeconds(audioBuf.length, turn.sampleRate) : 0,
          images: img ? 1 : 0,
          textChars: transcript.length + locationPrefix.length,
        });
        const wavAudio = useMuseNativeVoiceInput ? pcm16ToWav(audioBuf, turn.sampleRate || 16000) : undefined;
        const museReqId = `m_${crypto.randomBytes(5).toString("hex")}`;
        turn.museRequestId = museReqId;
        const baseMusePrompt = transcript || (img ? "What do you see?" : useMuseNativeVoiceInput ? "" : "Hello");
        const musePrompt = [
          locationPrefix,
          turn.replyTo ? `[Re: ${turn.replyTo.title} — "${turn.replyTo.snippet.slice(0, 240)}"]` : "",
          baseMusePrompt,
        ]
          .filter(Boolean)
          .join("\n");
        const museResp = await muse.askMuse(
          musePrompt,
          img,
          {
            requestId: museReqId,
            wavAudio,
            outputModality: wantNativeVoice ? "voice" : "text",
            onStatus: (label) => {
              if (!turn.cancelled && label) {
                sendDevice({ type: "tool_status", turn_id: turn.turnId, tool: "muse", label });
              }
            },
            onDelta: (delta, fullText) => {
              clearThinkingAck();
              if (turn.cancelled) return;
              sendDevice({
                type: "turn_delta",
                turn_id: turn.turnId,
                delta,
                full_text: fullText.slice(0, 2400),
              });
              if (!wantNativeVoice && delta) {
                deltaBuf += delta;
                flushCompleteSentences(false);
              }
            },
            onTtsMp3Chunk: wantNativeVoice
              ? (chunk, isFinal) => {
                  clearThinkingAck();
                  if (turn.cancelled) {
                    mp3DecoderRef.current?.cancel();
                    return;
                  }
                  if (!mp3DecoderRef.current && chunk.length > 0) {
                    mp3DecoderRef.current = new Mp3ToPcm24kDecoder((pcm24k) => {
                      if (turn.cancelled) return;
                      streamedTtsAlready = true;
                      if (!speakingSent) {
                        speakingSent = true;
                        sendDevice({ type: "turn_state", turn_id: turn.turnId, state: "speaking", transcript });
                      }
                      if (!firstAudioAt) firstAudioAt = Date.now();
                      sendTtsAudio(turn.turnId, ttsSeq++, pcm24k, 24000);
                    });
                  }
                  if (chunk.length > 0) {
                    mp3DecoderRef.current?.write(chunk);
                  }
                  if (isFinal) {
                    mp3DecoderRef.current?.end();
                  }
                }
              : undefined,
          }
        );

        if (mp3DecoderRef.current) {
          mp3DecoderRef.current.end();
          const produced = await mp3DecoderRef.current.waitDone();
          if (produced) streamedTtsAlready = true;
        } else if (!wantNativeVoice && !museResp.pending) {
          flushCompleteSentences(true);
        }

        const museName = museResp.museName || "Muse";
        if (museResp.pending) {
          // Muse accepted the request and is still working or awaiting iPhone approval.
          // Never fall back to Gemini here, or Gemini will contradict Muse while Muse proceeds.
          // A pending approval's details beat Muse's partial reply: the owner needs to
          // know what they're being asked to approve on the phone.
          const approval = museResp.reason === "awaiting_approval" ? museResp.approval : undefined;
          const spoken = approval
            ? approval.spoken
            : museResp.reply
              ? museResp.reply
              : museResp.reason === "awaiting_approval"
                ? `${museName} needs your approval in the Muse app on your phone. I'll update you here once it's done.`
                : `${museName} is still working on that. Check the Muse app on your phone in case it needs your approval—I'll update you here when it finishes.`;
          const emotion: EdisonEmotion = "focused";
          sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion });
          result = {
            title: museResp.reason === "awaiting_approval" ? `${museName} · Approval Needed` : `${museName} · Working`,
            spokenReply: spoken,
            cardBody: approval
              ? approval.card
              : museResp.lastStatus && !museResp.reply ? `${spoken}\n\nStatus: ${museResp.lastStatus}` : spoken,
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
        mp3DecoderRef.current?.cancel();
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
        } else if (activeEngine === "edison") {
          // User explicitly selected Edison (Meta Muse) — do not silently answer as Gemini.
          const museName = muse.museName || "Edison";
          const msg = `${museName} isn't reachable right now. Try again in a moment, or switch engines to Auto or Gemini.`;
          console.error("[gateway] Edison-only turn failed before delivery:", err.message);
          sendDevice({ type: "turn_emotion", turn_id: turn.turnId, emotion: "warning" });
          result = {
            title: `${museName} Offline`,
            spokenReply: msg,
            cardBody: `${msg}\n\n(${err.message})`,
            transcript,
            emotion: "warning",
          };
        } else {
          // Auto mode and request failed before reaching Edison — safe to fall back to Gemini.
          console.error("[gateway] Edison turn fallback to Gemini (pre-delivery error):", err.message);
        }
      } finally {
        clearThinkingAck();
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

    let geminiAnswered = false;
    if (!result && typeof provider.reasonStream === "function") {
      const vaultContext = transcript ? vault.search(transcript, 4) : vault.recentNotes(4);
      geminiAnswered = true;
      if (provider instanceof GeminiProvider) {
        egress.record("Google (Gemini)", {
          audioSeconds: transcript ? 0 : pcmSeconds(audioBuf.length, turn.sampleRate),
          images: turn.jpegImage || recentVisual?.jpeg ? 1 : 0,
          textChars: transcript.length + contextChars(vaultContext, vault.getProfile(), history),
        });
      }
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
          lifeOsContext: lifeOs.getPromptContext(900),
          history,
          toolRegistry,
          toolContext: toolCtx,
          whisper: turn.whisper,
          replyContext: formatReplyContext(turn.replyTo),
          location: locationSvc.promptLine(),
        },
        transcript,
        {
          onTranscript: (t) => {
            if (!transcript && t) {
              transcript = t;
              // With reply-first output the transcript can arrive after speech
              // started; don't flip the device back to "thinking" mid-reply.
              sendDevice({ type: "turn_state", turn_id: turn.turnId, state: speakingSent ? "speaking" : "thinking", transcript });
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
      geminiAnswered = true;
      if (provider instanceof GeminiProvider) {
        egress.record("Google (Gemini)", {
          audioSeconds: transcript ? 0 : pcmSeconds(audioBuf.length, turn.sampleRate),
          images: turn.jpegImage || recentVisual?.jpeg ? 1 : 0,
          textChars: transcript.length + contextChars(vaultContext, "", history),
        });
      }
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
          userProfile: vault.getProfile(),
          lifeOsContext: lifeOs.getPromptContext(900),
          history,
          whisper: turn.whisper,
          replyContext: formatReplyContext(turn.replyTo),
          location: locationSvc.promptLine(),
        },
        transcript
      );
    }

    if (turn.cancelled) return;

    const meta: Record<string, string> = {};
    // Which AI answered: shown as a badge on the R1's card.
    // Credit the engine that actually answered (Auto mode can fall back from Muse).
    meta.engine =
      useMuse && !geminiAnswered ? `Muse · ${muse.museName || "Muse"}` : provider instanceof GeminiProvider ? "Gemini" : provider.name;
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
      pushHudState();
    } else if (toolCtx.savedVaultNotes.length > 0) {
      meta.vault_note = toolCtx.savedVaultNotes[0];
    }

    if (result.agentTask) {
      const job = enqueueAgentJob(result.agentTask.prompt, result.agentTask.worker, undefined, undefined, "voice turn");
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
      await ttsPipe.drain();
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
    if (firstAudioAt) {
      voiceStats.server_first_audio_ms = firstAudioAt - turnEndAt;
      console.log(`[voice] ${turn.turnId} (${turn.mode}): first audio ${firstAudioAt - turnEndAt} ms after turn_end`);
    }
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
  let sentenceSent = false;
  const cleanText = cleanSpokenText(text);
  if (cleanText) {
    for await (const chunk of synthesizeCounted(cleanText)) {
      if (turn.cancelled) break;
      if (!sentenceSent) {
        sentenceSent = true;
        sendDevice({ type: "tts_sentence", turn_id: turn.turnId, index: 0, text: cleanText });
      }
      sendTtsAudio(turn.turnId, seq++, chunk.pcm16, chunk.sampleRate);
    }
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
  const clean = cleanSpokenText(text).slice(0, 2000);
  if (!clean) return;
  const turn: ActiveTurn = {
    turnId,
    mode: "ask",
    sampleRate: 16000,
    audioChunks: [],
    cancelled: false,
    startedAt: Date.now(),
  };
  activeTurns.set(turnId, turn);
  try {
    sendDevice({ type: "turn_state", turn_id: turnId, state: "speaking" });
    let seq = 0;
    let sentenceSent = false;
    for await (const chunk of synthesizeCounted(clean)) {
      if (turn.cancelled) break;
      if (!sentenceSent) {
        sentenceSent = true;
        sendDevice({ type: "tts_sentence", turn_id: turnId, index: 0, text: clean });
      }
      sendTtsAudio(turnId, seq++, chunk.pcm16, chunk.sampleRate);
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


const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);

    // Phase 7: Tailscale Companion Web Dashboard SPA at GET /
    if (req.method === "GET" && (url.pathname === "/" || url.pathname === "/index.html")) {
      const htmlPath = path.join(GATEWAY_ROOT, "public", "index.html");
      if (fs.existsSync(htmlPath)) {
        const html = fs.readFileSync(htmlPath, "utf8");
        res.writeHead(200, {
          "Content-Type": "text/html; charset=utf-8",
          "Content-Length": Buffer.byteLength(html),
          "Cache-Control": "no-store",
        });
        res.end(html);
        return;
      }
    }

    // Interactive Three.js PBR 3D Plush Muse Studio at GET /3d
    if (req.method === "GET" && (url.pathname === "/3d" || url.pathname === "/3d/" || url.pathname === "/muse-3d.html")) {
      const htmlPath = path.join(GATEWAY_ROOT, "public", "muse-3d.html");
      if (fs.existsSync(htmlPath)) {
        const html = fs.readFileSync(htmlPath, "utf8");
        res.writeHead(200, {
          "Content-Type": "text/html; charset=utf-8",
          "Content-Length": Buffer.byteLength(html),
          "Cache-Control": "no-store",
        });
        res.end(html);
        return;
      }
    }

    // The R1's Privacy page: what left for outside services today (counts only).
    if (req.method === "GET" && url.pathname === "/api/privacy/today") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      return writeJson(res, 200, {
        ok: true,
        ...egress.today(),
        stays_local: [
          "Vault files are stored on this gateway; notes that match a question are sent along as context (counted above)",
          `Muse (Meta) can read only: ${museVaultScope.describe()}`,
          "Agent jobs run on your Mac, but the agent CLI you pick (Claude Code, Codex, ...) sends the prompt and the files it reads to its own provider",
          "Approval PIN and history",
        ],
      });
    }

    // The R1's History page: recent approvals and decisions, newest first.
    if (req.method === "GET" && url.pathname === "/api/ledger") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const limit = Math.max(1, Math.min(100, Number(url.searchParams.get("limit") || 40)));
      return writeJson(res, 200, { ok: true, entries: approvalHistory(limit) });
    }

    if (req.method === "GET" && url.pathname === "/health") {
      // Without a token, only liveness: the details (bridge host, workspaces,
      // vault path, tools) are for the owner's device and web UI.
      if (!auth.has(req, "admin", "device")) return writeJson(res, 200, { ok: true });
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
        voice: voiceStats,
        pending_pushes: pushQueue.size,
        mac_bridge_online: isBridgeOnline(),
        mac_bridge_host: bridgeHostname,
        mac_bridge_workspaces: bridgeWorkspaces,
        mac_bridge_workers: bridgeWorkers,
        muse_paired: muse.isPaired(),
        muse_connected: muse.connected,
        muse_name: muse.museName,
        vault: vault.stats(),
        jobs_count: vault.listJobs(100).length,
        ota: readOtaManifest(),
      });
    }

    if (req.method === "POST" && url.pathname === "/api/engine") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { engine?: string };
      const chosen = usableEngine(parseEngineChoice(body.engine));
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
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { persona?: string };
      activePersona = parsePersonaChoice(body.persona);
      persistEnvVar("ACTIVE_PERSONA", activePersona);
      sendWelcome();
      return writeJson(res, 200, { ok: true, active_persona: activePersona });
    }

    if (req.method === "GET" && url.pathname === "/api/brief") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const rawReason = url.searchParams.get("reason");
      const reason = rawReason === "manual" || rawReason === "morning" || rawReason === "catchup" ? rawReason : undefined;
      const briefing = buildPersonalBriefing({
        vault,
        lifeOs,
        museName: muse.museName || "Jarvis",
        museConnected: muse.connected,
        macBridgeOnline: isBridgeOnline(),
        timeZone: USER_TZ,
        reason,
      });
      return writeJson(res, 200, { ok: true, briefing });
    }

    if (req.method === "POST" && url.pathname === "/api/push") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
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
      if (!auth.has(req, "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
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
      pushHudState();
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
      if (!auth.has(req, "admin", "device")) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const el = provider instanceof GeminiProvider ? provider.getElevenLabs() : null;
      const voices: Array<{ id: string; name: string; category: string }> = [];
      if (muse.isPaired()) {
        voices.push({
          id: "muse_native",
          name: `${muse.museName || "Muse"} (Native Muse Voice)`,
          category: "muse",
        });
      }
      if (el) {
        voices.push(...(await el.listVoices()));
      }
      const currentId = museVoiceMode === "muse_native" ? "muse_native" : el ? el.voiceId : "";
      return writeJson(res, 200, { ok: true, current_id: currentId, voices });
    }

    if (req.method === "POST" && url.pathname === "/api/voices/select") {
      if (!auth.has(req, "admin", "device")) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const body = (await readJsonBody(req)) as { voice_id?: string };
      const voiceId = (body.voice_id || "").trim();
      if (voiceId === "muse_native") {
        museVoiceMode = "muse_native";
        persistEnvVar("MUSE_VOICE_MODE", museVoiceMode);
        sendWelcome();
        return writeJson(res, 200, { ok: true, voice_id: "muse_native" });
      }
      if (!/^[A-Za-z0-9_-]{8,64}$/.test(voiceId)) {
        return writeJson(res, 400, { ok: false, error: "invalid_voice_id" });
      }
      const el = provider instanceof GeminiProvider ? provider.getElevenLabs() : null;
      if (!el) return writeJson(res, 400, { ok: false, error: "elevenlabs_not_configured" });
      museVoiceMode = "elevenlabs";
      persistEnvVar("MUSE_VOICE_MODE", museVoiceMode);
      el.setVoiceId(voiceId);
      persistEnvVar("ELEVENLABS_VOICE_ID", voiceId);
      sendWelcome();
      return writeJson(res, 200, { ok: true, voice_id: voiceId });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/search") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const q = url.searchParams.get("q") || "";
      const limit = Math.max(1, Math.min(30, Number(url.searchParams.get("limit") || 12)));
      const qEmb = q.trim() && provider instanceof GeminiProvider ? await embedCounted(q) : null;
      return writeJson(res, 200, { ok: true, notes: vault.hybridSearch(q, qEmb?.values ?? null, limit) });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/recent") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const folder = url.searchParams.get("folder") || "";
      const limit = Math.max(1, Math.min(50, Number(url.searchParams.get("limit") || 20)));
      return writeJson(res, 200, { ok: true, notes: vault.listNotes({ folder, limit }) });
    }

    if (req.method === "GET" && url.pathname.startsWith("/api/vault/note/")) {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const noteId = decodeURIComponent(url.pathname.slice("/api/vault/note/".length));
      const note = vault.getNote(noteId);
      if (!note) return writeJson(res, 404, { ok: false, error: "note_not_found" });
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "PUT" && url.pathname.startsWith("/api/vault/note/")) {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const noteId = decodeURIComponent(url.pathname.slice("/api/vault/note/".length));
      const body = (await readJsonBody(req)) as { body?: string };
      if (typeof body.body !== "string") return writeJson(res, 400, { ok: false, error: "missing_body" });
      const updated = vault.editNoteBody(noteId, body.body);
      if (!updated) return writeJson(res, 404, { ok: false, error: "note_not_found" });
      pushHudState();
      return writeJson(res, 200, { ok: true, note: updated });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/assets") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      return writeJson(res, 200, { ok: true, assets: vault.listAssets(40) });
    }

    if (req.method === "GET" && url.pathname.startsWith("/api/vault/asset/")) {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const rawName = decodeURIComponent(url.pathname.slice("/api/vault/asset/".length));
      if (!/^[A-Za-z0-9._-]+\.(jpe?g|png|webp)$/i.test(rawName)) {
        return writeJson(res, 400, { ok: false, error: "invalid_asset_name" });
      }
      const assetPath = path.join(vault.rootDir, "assets", rawName);
      if (!fs.existsSync(assetPath)) return writeJson(res, 404, { ok: false, error: "asset_not_found" });
      const st = fs.statSync(assetPath);
      const mime = rawName.toLowerCase().endsWith(".png")
        ? "image/png"
        : rawName.toLowerCase().endsWith(".webp")
          ? "image/webp"
          : "image/jpeg";
      res.writeHead(200, { "Content-Type": mime, "Content-Length": st.size, "Cache-Control": "private, max-age=3600" });
      fs.createReadStream(assetPath).pipe(res);
      return;
    }

    if (req.method === "GET" && url.pathname === "/api/agents/jobs") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      return writeJson(res, 200, {
        ok: true,
        mac_bridge_online: isBridgeOnline(),
        workspaces: bridgeWorkspaces,
        workers: bridgeWorkers,
        jobs: vault.listJobs(30),
      });
    }

    if (req.method === "POST" && url.pathname === "/api/agents/jobs") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { prompt?: string; worker?: string; workspace?: string; parent_job_id?: string };
      const prompt = (body.prompt || "").trim();
      if (!prompt) return writeJson(res, 400, { ok: false, error: "missing_prompt" });
      const job = enqueueAgentJob(prompt, body.worker || "default", body.workspace, body.parent_job_id, "web UI");
      return writeJson(res, 200, { ok: true, job });
    }

    const agentActMatch = url.pathname.match(/^\/api\/agents\/jobs\/([^/]+)\/(approve|cancel|retry|answer)$/);
    if (req.method === "POST" && agentActMatch) {
      if (!auth.has(req, "admin")) return writeJson(res, 401, { ok: false, error: "admin_required" });
      const jobId = decodeURIComponent(agentActMatch[1]);
      const action = agentActMatch[2];
      const job = vault.getJob(jobId);
      if (!job) return writeJson(res, 404, { ok: false, error: "job_not_found" });

      if (action === "cancel") {
        job.status = "failed";
        job.approval = null;
        job.question = null;
        job.summary = "Cancelled from Companion Web UI";
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        sendBridge({ type: "job_cancel", job_id: jobId });
        broadcastAgentState();
        return writeJson(res, 200, { ok: true, job });
      }
      if (action === "retry") {
        const retried = enqueueAgentJob(job.prompt, job.worker, job.workspace, job.job_id, "web UI retry");
        return writeJson(res, 200, { ok: true, job: retried });
      }
      const body = (await readJsonBody(req).catch(() => ({}))) as { approved?: boolean; answer?: string; pin?: string };
      if (action === "approve") {
        if (!job.approval) return writeJson(res, 400, { ok: false, error: "no_pending_approval" });
        const approved = Boolean(body.approved);
        if (approved) {
          const pinErr = checkApprovalPin(body.pin);
          if (pinErr) return writeJson(res, 403, { ok: false, error: pinErr });
        }
        if (isLaunchApproval(job)) {
          if (approved) {
            releaseApprovedJob(job, "from Companion Web UI");
          } else {
            job.approval = null;
            job.status = "failed";
            job.summary = "Rejected from Companion Web UI before it ran";
            job.updated_at = new Date().toISOString();
            vault.upsertJob(job);
            broadcastAgentState();
          }
          return writeJson(res, 200, { ok: true, job });
        }
        const aid = job.approval.approval_id;
        job.approval = null;
        job.status = approved ? "running" : "failed";
        job.summary = approved ? "Approved from Companion Web UI; resuming…" : "Rejected from Companion Web UI";
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        sendBridge({ type: "job_approval_decision", job_id: jobId, approval_id: aid, approved });
        broadcastAgentState();
        return writeJson(res, 200, { ok: true, job });
      }
      if (action === "answer") {
        if (!job.question) return writeJson(res, 400, { ok: false, error: "no_pending_question" });
        const answer = String(body.answer || "").trim();
        const qid = job.question.question_id;
        job.question = null;
        job.status = "running";
        job.summary = `Answered: ${answer.slice(0, 80)}`;
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        sendBridge({ type: "job_question_answer", job_id: jobId, question_id: qid, answer });
        broadcastAgentState();
        return writeJson(res, 200, { ok: true, job });
      }
    }

    if (req.method === "GET" && url.pathname === "/api/admin/pairing") {
      if (!auth.has(req, "admin")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const suggestedUrl = `http://${req.headers.host || `127.0.0.1:${PORT}`}`;
      const qrUri = `r1cfg://pair?url=${encodeURIComponent(suggestedUrl)}&token=${encodeURIComponent(DEVICE_TOKEN)}`;
      return writeJson(res, 200, { ok: true, suggested_url: suggestedUrl, device_token: DEVICE_TOKEN, qr_uri: qrUri });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/append") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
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
      pushHudState();
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/checklist/toggle") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { note_id?: string; line_index?: number };
      if (!body.note_id || typeof body.line_index !== "number") {
        return writeJson(res, 400, { ok: false, error: "missing_note_id_or_line_index" });
      }
      const resToggle = vault.toggleChecklistItem(body.note_id, body.line_index);
      if (!resToggle) return writeJson(res, 404, { ok: false, error: "checklist_item_not_found" });
      pushHudState();
      return writeJson(res, 200, { ok: true, ...resToggle });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/digest") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req).catch(() => ({}))) as { date?: string };
      const note = await generateDailyDigest(body.date);
      pushHudState();
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "GET" && url.pathname === "/api/vault/profile") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      return writeJson(res, 200, { ok: true, profile: vault.getProfile(8000) });
    }

    if (req.method === "POST" && url.pathname === "/api/vault/profile") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { fact?: string };
      if (!body.fact?.trim()) return writeJson(res, 400, { ok: false, error: "missing_fact" });
      const r = lifeOs.remember({ content: body.fact, category: "fact" });
      pushHudState();
      return writeJson(res, 200, { ok: true, path: "memory/profile.md", added: r.added, memory_id: r.memory.id });
    }

    if (req.method === "POST" && url.pathname === "/api/memo/long") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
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
      pushHudState();
      return writeJson(res, 200, { ok: true, note });
    }

    if (req.method === "POST" && url.pathname === "/api/tts") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { text?: string };
      const text = cleanSpokenText(body.text || "").slice(0, 2000);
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
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const body = (await readJsonBody(req)) as { label?: string; duration_sec?: number };
      const rawSecs = Number(body.duration_sec);
      if (!Number.isFinite(rawSecs) || rawSecs <= 0) {
        return writeJson(res, 400, { ok: false, error: "invalid_duration" });
      }
      const secs = Math.max(1, Math.min(86400, Math.round(rawSecs)));
      const label = (body.label || "Timer").trim().slice(0, 48) || "Timer";
      const t = setTrackedTimer(label, secs);
      return writeJson(res, 200, { ok: true, ...t });
    }

    if (req.method === "GET" && url.pathname.startsWith("/api/muse/media/")) {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const file = path.basename(decodeURIComponent(url.pathname.slice("/api/muse/media/".length)));
      if (!/^[a-zA-Z0-9._-]+$/.test(file)) return writeJson(res, 400, { ok: false, error: "invalid_media_id" });
      const full = path.join(MUSE_STATE_DIR, "media", file);
      if (!fs.existsSync(full)) return writeJson(res, 404, { ok: false, error: "not_found" });
      const ext = path.extname(file).toLowerCase();
      const ct =
        ext === ".png" ? "image/png" : ext === ".webp" ? "image/webp" : ext === ".gif" ? "image/gif" : "image/jpeg";
      const buf = fs.readFileSync(full);
      res.writeHead(200, { "Content-Type": ct, "Content-Length": buf.length, "Cache-Control": "private, max-age=300" });
      res.end(buf);
      return;
    }

    if (req.method === "GET" && url.pathname === "/api/muse/avatar/meta") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const metaPath = path.join(MUSE_STATE_DIR, "avatar", "meta.json");
      if (!fs.existsSync(metaPath)) return writeJson(res, 200, { ok: true, available: false });
      try {
        const meta = JSON.parse(fs.readFileSync(metaPath, "utf8")) as Record<string, unknown>;
        return writeJson(res, 200, {
          ok: true,
          available: fs.existsSync(path.join(MUSE_STATE_DIR, "avatar", "still.webp")),
          etag: meta.etag || "",
          bg_hex: meta.bg_hex || "",
          synced_at: meta.synced_at || 0,
        });
      } catch {
        return writeJson(res, 200, { ok: true, available: false });
      }
    }

    if (req.method === "GET" && url.pathname === "/api/muse/avatar/still") {
      if (!auth.has(req, "admin", "device")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const stillPath = path.join(MUSE_STATE_DIR, "avatar", "still.webp");
      if (!fs.existsSync(stillPath)) return writeJson(res, 404, { ok: false, error: "avatar_not_synced" });
      const buf = fs.readFileSync(stillPath);
      res.writeHead(200, { "Content-Type": "image/webp", "Content-Length": buf.length, "Cache-Control": "private, max-age=300" });
      res.end(buf);
      return;
    }

    if (req.method === "GET" && url.pathname === "/api/muse/guard/verify") {
      if (!auth.has(req, "admin", "device")) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      return writeJson(res, 200, MuseCommandGuard.verifyLedger(path.join(MUSE_STATE_DIR, "guard-ledger.jsonl")));
    }

    if (req.method === "GET" && url.pathname === "/api/ota/latest.json") {
      if (!auth.has(req, "admin", "device")) {
        return writeJson(res, 401, { ok: false, error: "unauthorized" });
      }
      const manifest = readOtaManifest();
      if (!manifest) return writeJson(res, 404, { ok: false, error: "no_ota_published" });
      return writeJson(res, 200, manifest);
    }

    if (req.method === "GET" && url.pathname === "/api/ota/home.apk") {
      if (!auth.has(req, "admin", "device")) {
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
      if (!auth.has(req, "admin")) return writeJson(res, 401, { ok: false, error: "unauthorized" });
      const newToken = `r1_revoked_${crypto.randomBytes(16).toString("hex")}`;
      const revokedList = [...readEnvFileVar(ENV_FILE, "R1_REVOKED_DEVICE_TOKENS").split(",").filter(Boolean), tokenFingerprint(DEVICE_TOKEN)]
        .slice(-10)
        .join(",");
      DEVICE_TOKEN = newToken;
      // Drop the connected device first: the revoke takes effect even if saving fails.
      if (deviceWs) {
        try {
          deviceWs.close(4001, "device_token_revoked");
        } catch {}
        deviceWs = null;
      }
      // Persist, or a restart (systemd Restart=always) would bring the revoked token back.
      try {
        // Revoked list first: if only the second write fails, the old token still can't come back.
        persistEnvVar("R1_REVOKED_DEVICE_TOKENS", revokedList, true);
        persistEnvVar("DEVICE_TOKEN", newToken, true);
      } catch (err) {
        console.error(`[SECURITY] revoked device token could not be persisted to ${ENV_FILE}: ${String(err)}`);
        return writeJson(res, 500, { ok: false, error: "revoke_not_persisted", new_device_token: newToken });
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
  if (url.pathname === "/ws/device") {
    if (!auth.has(req, "device")) {
      socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n");
      socket.destroy();
      return;
    }
    wss.handleUpgrade(req, socket, head, (ws) => handleDeviceSocket(ws));
    return;
  }

  if (url.pathname === "/ws/bridge") {
    if (!auth.has(req, "bridge")) {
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

function sendDeviceBinary(magic: number, payload: Buffer): void {
  if (!deviceWs || deviceWs.readyState !== WebSocket.OPEN || payload.length === 0) return;
  try {
    deviceWs.send(frame(magic, payload), { binary: true });
  } catch {}
}

// ---- Hands-Free Live Call Fallback Engine (when Muse VM /voice/realtime is 404 or Gemini active) ----

function computePcm16Rms(buf: Buffer): number {
  const samples = Math.floor(buf.length / 2);
  if (samples <= 0) return 0;
  let sumSq = 0;
  for (let i = 0; i + 1 < buf.length; i += 2) {
    const s = buf.readInt16LE(i) / 32768;
    sumSq += s * s;
  }
  return Math.sqrt(sumSq / samples);
}

class HandsFreeCallManager {
  active = false;
  mode: "voice" | "video" = "voice";
  held = false;
  private processing = false;
  private aiSpeakingUntilMs = 0;
  private turnGen = 0;
  private activeMuseReqId: string | null = null;

  // VAD state for 24 kHz mono PCM16LE (~40 ms frames = 1920 bytes)
  private preRoll: Buffer[] = [];
  private speechChunks: Buffer[] = [];
  private inSpeech = false;
  private speechMs = 0;
  private silenceMs = 0;
  private hotFrames = 0;
  private noiseFloor = 0.008;

  // Latest R1 camera JPEG snapshot for live VIDEO calls
  private latestFrame: Buffer | null = null;
  private latestFrameAt = 0;

  start(mode: "voice" | "video"): void {
    this.stop(false);
    this.active = true;
    this.mode = mode;
    this.held = false;
    this.processing = false;
    this.aiSpeakingUntilMs = 0;
    this.turnGen++;
    this.resetVad();
    this.latestFrame = null;
    this.latestFrameAt = 0;
    console.log(`[live-call] Hands-free ${mode} call LIVE`);
    sendDevice({ type: "call_state", state: "active", mode });
    sendDevice({
      type: "call_caption",
      response_id: `greet_${this.turnGen}`,
      text: mode === "video"
        ? "Video call live — show me anything and speak naturally!"
        : "Call live — speak naturally, no button needed!",
      final: false,
    });
  }

  private resetVad(): void {
    this.preRoll = [];
    this.speechChunks = [];
    this.inSpeech = false;
    this.speechMs = 0;
    this.silenceMs = 0;
    this.hotFrames = 0;
  }

  pushVideoFrame(jpeg: Buffer): void {
    if (!this.active || !jpeg || jpeg.length < 100) return;
    this.latestFrame = jpeg;
    this.latestFrameAt = Date.now();
  }

  setHold(held: boolean): void {
    if (!this.active) return;
    this.held = held;
    if (held) {
      this.resetVad();
      sendDevice({
        type: "call_caption",
        response_id: `hold_${this.turnGen}`,
        text: "Call on hold — tap RESUME to talk.",
        final: false,
      });
    } else {
      sendDevice({
        type: "call_caption",
        response_id: `resume_${this.turnGen}`,
        text: "Listening…",
        final: false,
      });
    }
  }

  bargeIn(): void {
    if (!this.active) return;
    this.turnGen++;
    if (this.activeMuseReqId) {
      muse.cancelRequest(this.activeMuseReqId);
      this.activeMuseReqId = null;
    }
    this.processing = false;
    this.aiSpeakingUntilMs = 0;
    this.resetVad();
    sendDevice({ type: "call_flush" });
    sendDevice({ type: "call_state", state: "active", mode: this.mode });
    sendDevice({
      type: "call_caption",
      response_id: `barge_${this.turnGen}`,
      text: "Listening…",
      final: false,
    });
  }

  stop(notifyDevice = true): void {
    const wasActive = this.active;
    this.active = false;
    this.held = false;
    this.processing = false;
    this.aiSpeakingUntilMs = 0;
    this.turnGen++;
    if (this.activeMuseReqId) {
      muse.cancelRequest(this.activeMuseReqId);
      this.activeMuseReqId = null;
    }
    this.resetVad();
    this.latestFrame = null;
    if (wasActive && notifyDevice) {
      sendDevice({ type: "call_state", state: "ended", mode: this.mode, reason: "hangup" });
    }
  }

  pushAudio(pcm24k: Buffer): void {
    if (!this.active || this.held || !pcm24k || pcm24k.length < 64) return;
    const now = Date.now();
    const frameMs = Math.max(10, Math.round((pcm24k.length * 1000) / (24000 * 2)));
    const rms = computePcm16Rms(pcm24k);
    const aiTalking = this.processing || now < this.aiSpeakingUntilMs + 320;

    if (aiTalking) {
      // Echo-safe barge-in: only interrupt if user speaks clearly louder than speaker playback
      const bargeThresh = Math.max(0.095, this.noiseFloor * 5.5);
      if (rms > bargeThresh) {
        this.hotFrames++;
        if (this.hotFrames >= 5) {
          console.log(`[live-call] Voice barge-in detected (rms=${rms.toFixed(3)})`);
          this.bargeIn();
          this.inSpeech = true;
          this.speechChunks = [Buffer.from(pcm24k)];
          this.speechMs = frameMs;
          this.silenceMs = 0;
        }
      } else {
        this.hotFrames = 0;
      }
      return;
    }

    if (!this.inSpeech) {
      this.noiseFloor = this.noiseFloor * 0.96 + Math.min(rms, 0.04) * 0.04;
      this.preRoll.push(Buffer.from(pcm24k));
      if (this.preRoll.length > 7) this.preRoll.shift();
    }

    const startThresh = Math.max(0.020, this.noiseFloor * 2.5);
    const keepThresh = Math.max(0.013, this.noiseFloor * 1.8);

    if (!this.inSpeech) {
      if (rms > startThresh) {
        this.hotFrames++;
        if (this.hotFrames >= 3) {
          this.inSpeech = true;
          this.speechChunks = [...this.preRoll, Buffer.from(pcm24k)];
          this.preRoll = [];
          this.speechMs = frameMs * this.speechChunks.length;
          this.silenceMs = 0;
          this.hotFrames = 0;
          sendDevice({
            type: "call_caption",
            response_id: `listen_${this.turnGen}`,
            text: "● Listening to you…",
            final: false,
          });
        }
      } else {
        this.hotFrames = 0;
      }
      return;
    }

    this.speechChunks.push(Buffer.from(pcm24k));
    this.speechMs += frameMs;
    if (rms > keepThresh) {
      this.silenceMs = 0;
    } else {
      this.silenceMs += frameMs;
    }

    if (this.silenceMs >= 760 || this.speechMs >= 16_000) {
      const captured = Buffer.concat(this.speechChunks);
      const durMs = this.speechMs;
      this.resetVad();
      if (durMs >= 320 && captured.length > 4800) {
        void this.handleUtterance(captured);
      } else {
        sendDevice({
          type: "call_caption",
          response_id: `idle_${this.turnGen}`,
          text: "Listening…",
          final: false,
        });
      }
    }
  }

  private async handleUtterance(pcm24k: Buffer): Promise<void> {
    const gen = this.turnGen;
    const respId = `lc_${crypto.randomBytes(4).toString("hex")}`;
    this.processing = true;
    sendDevice({ type: "call_state", state: "working", mode: this.mode });
    sendDevice({ type: "call_caption", response_id: respId, text: "Thinking…", final: false });

    try {
      if (provider instanceof GeminiProvider) {
        egress.record("Google (speech-to-text)", { audioSeconds: pcmSeconds(pcm24k.length, 24000) });
      }
      const stt = await provider.transcribe(pcm24k, 24000);
      if (!this.active || gen !== this.turnGen) return;
      const transcript = (stt.transcript || "").trim();
      if (!transcript || transcript.length < 2) {
        this.processing = false;
        sendDevice({ type: "call_state", state: "active", mode: this.mode });
        sendDevice({ type: "call_caption", response_id: respId, text: "Listening…", final: false });
        return;
      }

      console.log(`[live-call] User said: "${transcript}"`);
      sendDevice({
        type: "call_caption",
        response_id: respId,
        text: `You: "${transcript}"`,
        final: false,
      });

      const img =
        this.mode === "video" && this.latestFrame && Date.now() - this.latestFrameAt < 12_000
          ? this.latestFrame
          : undefined;
      const useMuse = shouldUseMuse("ask");
      let fullReply = "";
      let deltaBuf = "";
      let announcedSpeaking = false;
      // Set when a sentence is queued (announcedSpeaking only flips once its
      // audio arrives, which is too late to tell whether the reply was spoken).
      let queuedAny = false;
      const stale = () => !this.active || gen !== this.turnGen;
      const ttsPipe = new TtsPipeline(
        (text) => synthesizeCounted(text),
        (chunk) => {
          if (!announcedSpeaking) {
            announcedSpeaking = true;
            sendDevice({ type: "call_state", state: "active", mode: this.mode });
          }
          const chunkMs = Math.round((chunk.pcm16.length * 1000) / (Math.max(1, chunk.sampleRate) * 2));
          const now = Date.now();
          this.aiSpeakingUntilMs = Math.max(now, this.aiSpeakingUntilMs) + chunkMs;
          sendDeviceBinary(FRAME_CALL_AUDIO, chunk.pcm16);
        },
        stale,
        TTS_MAX_CONCURRENT
      );

      const enqueueTts = (sentence: string) => {
        const clean = cleanSpokenText(sentence);
        if (!clean || stale()) return;
        queuedAny = true;
        ttsPipe.enqueue(clean);
      };

      const flushSentences = (forceAll = false) => {
        if (!this.active || gen !== this.turnGen) return;
        if (forceAll) {
          const rest = deltaBuf.trim();
          deltaBuf = "";
          if (rest) enqueueTts(rest);
          return;
        }
        while (true) {
          const m = deltaBuf.match(/^([\s\S]{16,}?(?:[.!?](?:["')\]]+|\*{1,2})?(?=\s|$)|\n))/);
          if (!m) break;
          const s = m[1].trim();
          deltaBuf = deltaBuf.slice(m[1].length);
          if (s) enqueueTts(s);
        }
      };

      if (useMuse) {
        const reqId = `lc_m_${crypto.randomBytes(4).toString("hex")}`;
        this.activeMuseReqId = reqId;
        try {
          const locationPrefix = await museLocationPrefix(transcript);
          egress.record(`Muse (Meta) · ${muse.museName || "Muse"}`, { images: img ? 1 : 0, textChars: transcript.length + locationPrefix.length });
          const museResp = await muse.askMuse(
            [locationPrefix, img ? `[Live video call] ${transcript}` : transcript].filter(Boolean).join("\n"),
            img,
            {
              requestId: reqId,
              outputModality: "text",
              onDelta: (delta, fullText) => {
                if (!this.active || gen !== this.turnGen) return;
                fullReply = fullText;
                sendDevice({
                  type: "call_caption",
                  response_id: respId,
                  text: fullText.trim(),
                  final: false,
                });
                if (delta) {
                  deltaBuf += delta;
                  flushSentences(false);
                }
              },
            }
          );
          this.activeMuseReqId = null;
          if (!this.active || gen !== this.turnGen) return;
          fullReply = (museResp.reply || fullReply || "").trim();
          if (fullReply && !queuedAny && deltaBuf.length === 0) {
            deltaBuf = fullReply;
          }
          flushSentences(true);
        } catch (err) {
          this.activeMuseReqId = null;
          if (!this.active || gen !== this.turnGen) return;
          console.warn("[live-call] Muse turn failed, falling back to Gemini:", (err as Error).message);
          fullReply = "";
          deltaBuf = "";
        }
      }

      if (!fullReply && typeof provider.reasonStream === "function") {
        if (provider instanceof GeminiProvider) {
          egress.record("Google (Gemini)", {
            images: img ? 1 : 0,
            textChars: transcript.length + contextChars(vault.search(transcript, 3), vault.getProfile(), session.getHistory()),
          });
        }
        const callMode: R1Mode = img ? "see" : "ask";
        const callToolCtx: ToolContext = {
          mode: callMode,
          jpegImage: img,
          savedVaultNotes: [],
          queuedJobIds: [],
        };
        const res = await provider.reasonStream(
          {
            mode: callMode,
            persona: activePersona,
            sampleRate: 24000,
            jpegImage: img,
            textOverride: transcript,
            vaultContext: vault.search(transcript, 3),
            userProfile: vault.getProfile(),
            lifeOsContext: lifeOs.getPromptContext(900),
            history: session.getHistory(),
            toolRegistry,
            toolContext: callToolCtx,
            location: locationSvc.promptLine(),
          },
          transcript,
          {
            onSentence: (sentence) => {
              if (!this.active || gen !== this.turnGen) return;
              fullReply = fullReply ? `${fullReply} ${sentence}` : sentence;
              sendDevice({
                type: "call_caption",
                response_id: respId,
                text: fullReply.trim(),
                final: false,
              });
              enqueueTts(sentence);
            },
          }
        );
        if (!this.active || gen !== this.turnGen) return;
        fullReply = (res.spokenReply || fullReply || "").trim();
      }

      await ttsPipe.drain();
      if (!this.active || gen !== this.turnGen) return;
      if (fullReply) {
        session.recordExchange(img ? "see" : "ask", transcript, fullReply, img);
        sendDevice({
          type: "call_caption",
          response_id: respId,
          text: fullReply,
          final: true,
        });
      }
      sendDevice({ type: "call_state", state: "active", mode: this.mode });
    } catch (e) {
      console.error("[live-call] utterance error:", (e as Error).message);
      if (this.active && gen === this.turnGen) {
        sendDevice({ type: "call_state", state: "active", mode: this.mode });
        sendDevice({
          type: "call_caption",
          response_id: respId,
          text: "Didn't catch that — try saying it again!",
          final: false,
        });
      }
    } finally {
      if (gen === this.turnGen) {
        this.processing = false;
      }
    }
  }
}

const handsFreeCall = new HandsFreeCallManager();

function startUnifiedCall(
  callMode: "voice" | "video",
  opts: { fullDuplex?: boolean; threadId?: string }
): void {
  handsFreeCall.stop(false);
  museCall.hangup();

  if (!muse.isPaired() || activeEngine === "gemini" || activeEngine === "live") {
    handsFreeCall.start(callMode);
    return;
  }

  let nativeEverActive = false;
  let fellBack = false;
  museCall.start(callMode, opts, {
    onState: (state, mode, reason, error) => {
      if (fellBack) return;
      if (state === "active") {
        nativeEverActive = true;
        sendDevice({ type: "call_state", state, mode, reason, error });
        return;
      }
      if (
        state === "error" &&
        error &&
        (error.includes("404") ||
          error.toLowerCase().includes("refused") ||
          error.toLowerCase().includes("call join failed") ||
          (!nativeEverActive && error.toLowerCase().includes("failed")))
      ) {
        fellBack = true;
        console.log(`[gateway] Muse native ${callMode} call unavailable (${error}) -> activating Live Hands-Free Call`);
        handsFreeCall.start(callMode);
        return;
      }
      sendDevice({ type: "call_state", state, mode, reason, error });
    },
    onAudioDown: (pcm24k) => {
      if (!fellBack) sendDeviceBinary(FRAME_CALL_AUDIO, pcm24k);
    },
    onVideoUnit: (h264Unit) => {
      if (!fellBack) sendDeviceBinary(FRAME_CALL_VIDEO, h264Unit);
    },
    onCaption: (ev) => {
      if (!fellBack) {
        sendDevice({
          type: "call_caption",
          response_id: ev.response_id,
          delta: ev.delta,
          text: ev.text,
          final: ev.final,
        });
      }
    },
    onFlush: () => {
      if (!fellBack) sendDevice({ type: "call_flush" });
    },
  });
}


function handleDeviceSocket(ws: WebSocket): void {
  startHeartbeat(ws, "R1 device");
  if (deviceWs && deviceWs !== ws) {
    try {
      deviceWs.close(1000, "replaced");
    } catch {}
  }
  deviceWs = ws;
  console.log("[gateway] R1 device connected");

  sendWelcome();
  broadcastAgentState();

  ws.on("message", (raw, isBinary) => {
    if (isBinary) {
      const buf = Buffer.isBuffer(raw)
        ? raw
        : Array.isArray(raw)
          ? Buffer.concat(raw)
          : Buffer.from(raw as ArrayBuffer);
      if (buf.length > 2 && buf[0] === FRAME_TURN_AUDIO_UP) {
        const up = decodeTurnAudioFrame(buf);
        const t = up ? activeTurns.get(up.turnId) : undefined;
        if (up && t && !t.cancelled) appendTurnAudio(t, up.pcm);
        return;
      }
      if (buf.length > 1 && buf[0] === FRAME_CALL_AUDIO) {
        const pcm = buf.subarray(1);
        if (handsFreeCall.active) {
          handsFreeCall.pushAudio(pcm);
        } else {
          museCall.pushAudio(pcm);
        }
      }
      return;
    }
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
        console.log(`[gateway] hello from ${msg.device_id} v${msg.app_version} caps=${Array.isArray(msg.caps) ? msg.caps.join(",") : ""}`);
        socketCaps.set(ws, new Set(Array.isArray(msg.caps) ? msg.caps.map(String) : []));
        if (socketHas(ws, "hud_v1")) {
          pushHudState();
        }
        if (typeof msg.active_turn === "string" && msg.active_turn && !activeTurns.has(msg.active_turn)) {
          // The R1 reconnected still waiting on a turn this gateway doesn't have (it restarted, or
          // the reply went into the dead connection). Tell it, or it shows "working" forever.
          console.log(`[gateway] R1 was waiting on unknown turn ${msg.active_turn}; told it the turn was lost`);
          sendDevice({
            type: "turn_state",
            turn_id: msg.active_turn,
            state: "lost",
            error: "That request was lost when the connection reset. Ask again.",
          });
        }
        setTimeout(maybeRefreshLocationInBackground, 2_000);
        if (pushQueue.size > 0) {
          setTimeout(() => pushQueue.flush(ws), 150);
        }
        break;
      case "push_ack":
        pushQueue.confirm(msg.id);
        break;
      case "turn_start": {
        maybeRefreshLocationInBackground();
        const turn: ActiveTurn = {
          turnId: msg.turn_id,
          mode: msg.mode,
          seeSubMode: msg.see_submode,
          targetLang: msg.target_lang,
          sampleRate: msg.sample_rate || 16000,
          audioChunks: [],
          cancelled: false,
          startedAt: Date.now(),
          audioBytes: 0,
          whisper: msg.whisper ? true : undefined,
          replyTo: msg.reply_to,
        };
        activeTurns.set(msg.turn_id, turn);
        // Engine "live": open the realtime session now, so it is set up while the user talks.
        if (activeEngine === "live" && turn.mode === "ask") startLiveTurn(turn);
        sendDevice({ type: "turn_state", turn_id: msg.turn_id, state: "listening" });
        break;
      }
      case "audio_chunk": {
        const t = activeTurns.get(msg.turn_id);
        if (t && !t.cancelled && msg.pcm_b64) appendTurnAudio(t, Buffer.from(msg.pcm_b64, "base64"));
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
        if (t && !t.cancelled && !t.finishing) {
          if (msg.whisper) t.whisper = true;
          t.finishing = true;
          void finishTurn(t, msg.text_override);
        }
        break;
      }
      case "request_brief": {
        const brief = buildPersonalBriefing({
          vault,
          lifeOs,
          museName: muse.museName || "Jarvis",
          museConnected: muse.connected,
          macBridgeOnline: isBridgeOnline(),
          timeZone: USER_TZ,
          reason: msg.reason,
        });
        deliverOrQueueProactivePush({
          id: `brief_${crypto.randomBytes(4).toString("hex")}`,
          source: muse.museName || "Jarvis",
          title: brief.tag,
          body: brief.body,
          emotion: brief.emotion,
          speak: msg.reason === "manual",
          spokenText: brief.spoken,
          prop: brief.prop,
        });
        pushHudState();
        break;
      }
      case "request_hud": {
        pushHudState();
        break;
      }
      case "hud_action": {
        if (msg.action === "toggle_task" && msg.target_id) {
          lifeOs.toggleTask(msg.target_id);
        } else if (msg.action === "checkin_habit" && msg.target_id) {
          lifeOs.checkinHabit(msg.target_id);
        } else if (msg.action === "start_focus") {
          const label = msg.target_id?.trim() || "Deep Focus";
          const secs = 25 * 60;
          lifeOs.startFocus(label, secs);
          setTrackedTimer(`Focus: ${label}`, secs);
          break;
        } else if (msg.action === "stop_focus") {
          lifeOs.stopFocus("cancelled");
          const focusTimerIds = lifeOs.cancelFocusTimers();
          if (focusTimerIds.length > 0) {
            for (const tid of focusTimerIds) {
              cancelTrackedTimer(tid);
            }
          } else {
            pushHudState();
          }
          break;
        }
        pushHudState();
        break;
      }
      case "barge_in": {
        const t = activeTurns.get(msg.turn_id);
        if (t) cancelAndDropTurn(t, "barge-in");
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
        activeEngine = usableEngine(parseEngineChoice(msg.engine));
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
      case "set_muse_config": {
        if (msg.voice_mode) {
          museVoiceMode = parseMuseVoiceMode(msg.voice_mode);
          persistEnvVar("MUSE_VOICE_MODE", museVoiceMode);
        }
        if (msg.input_mode) {
          museInputMode = parseMuseInputMode(msg.input_mode);
          persistEnvVar("MUSE_INPUT_MODE", museInputMode);
        }
        console.log(`[gateway] Muse config updated: voice=${museVoiceMode} input=${museInputMode}`);
        sendWelcome();
        break;
      }
      case "device_telemetry": {
        const rawMsg = msg as unknown as Record<string, unknown>;
        const tel: DeviceTelemetry = (rawMsg.telemetry && typeof rawMsg.telemetry === "object")
          ? (rawMsg.telemetry as DeviceTelemetry)
          : {
              battery_pct: typeof rawMsg.battery_pct === "number" ? rawMsg.battery_pct : -1,
              charging: Boolean(rawMsg.charging),
              wifi_rssi: typeof rawMsg.wifi_rssi === "number" ? rawMsg.wifi_rssi : undefined,
              volume_pct: typeof rawMsg.volume_pct === "number" ? rawMsg.volume_pct : undefined,
              screen_on: typeof rawMsg.screen_on === "boolean" ? rawMsg.screen_on : true,
            };
        latestTelemetry = { ...tel, updated_at: new Date().toISOString() };
        if (typeof rawMsg.voice_latency_ms === "number" && rawMsg.voice_latency_ms >= 0) {
          voiceStats.device_release_to_audio_ms = rawMsg.voice_latency_ms;
        }
        break;
      }
      case "r1_skill_result": {
        const rawMsg = msg as unknown as Record<string, unknown>;
        const waiter = pendingSkillCalls.get(msg.call_id);
        if (waiter) {
          pendingSkillCalls.delete(msg.call_id);
          const payload = (msg.payload ?? rawMsg.data) as Record<string, unknown> | undefined;
          waiter.resolve({ ok: Boolean(msg.ok), payload, error: msg.error });
        }
        break;
      }
      case "muse_cmd_confirm_decision": {
        const waiter = pendingCmdConfirms.get(msg.confirm_id);
        if (waiter) {
          pendingCmdConfirms.delete(msg.confirm_id);
          let ok = Boolean(msg.approved);
          if (ok && waiter.requirePin && checkApprovalPin(msg.pin) !== null) {
            ok = false;
          }
          waiter.resolve(ok);
        }
        break;
      }
      case "muse_option_select": {
        muse.selectOption({
          widget_id: msg.widget_id,
          message_id: msg.message_id,
          option_index: msg.option_index,
          option_text: msg.option_text,
          state_version: msg.state_version,
        });
        break;
      }
      case "muse_side_chat": {
        const rawMsg = msg as unknown as Record<string, unknown>;
        if (typeof rawMsg.enabled === "boolean") {
          muse.setSideChat(rawMsg.enabled ? `r1_side_${Date.now()}` : null);
        } else {
          muse.setSideChat(msg.session_id ?? null);
        }
        break;
      }
      case "muse_history_sync": {
        muse.syncChatHistory(msg.limit ?? 6);
        break;
      }
      case "muse_avatar_refresh": {
        muse.refreshAvatar(true);
        break;
      }
      case "call_start": {
        const callMode = msg.mode === "video" ? "video" : "voice";
        startUnifiedCall(callMode, { fullDuplex: Boolean(msg.full_duplex), threadId: msg.thread_id });
        break;
      }
      case "call_video_frame": {
        if (handsFreeCall.active && msg.jpeg_b64) {
          handsFreeCall.pushVideoFrame(Buffer.from(msg.jpeg_b64, "base64"));
        }
        break;
      }
      case "call_barge_in": {
        if (handsFreeCall.active) handsFreeCall.bargeIn();
        else museCall.bargeIn();
        break;
      }
      case "call_hold": {
        if (handsFreeCall.active) handsFreeCall.setHold(Boolean(msg.held));
        else museCall.setHold(Boolean(msg.held));
        break;
      }
      case "call_hangup": {
        handsFreeCall.stop(true);
        museCall.hangup();
        break;
      }
      case "wake_word_triggered": {
        console.log("[gateway] R1 docked wake word triggered -> starting live voice call");
        startUnifiedCall("voice", { fullDuplex: false });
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
          const pinErr = checkApprovalPin(msg.pin);
          if (pinErr) {
            sendDevice({ type: "approval_result", approval_id: msg.approval_id, ok: false, error: pinErr });
            break;
          }
        }
        if (isLaunchApproval(job)) {
          if (msg.approved) {
            releaseApprovedJob(job, "on R1");
          } else {
            job.approval = null;
            job.status = "failed";
            job.summary = "Rejected on R1 before it ran";
            job.updated_at = new Date().toISOString();
            vault.upsertJob(job);
            broadcastAgentState();
          }
          sendDevice({ type: "approval_result", approval_id: msg.approval_id, ok: true });
          break;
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
      case "agent_cancel": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        job.status = "failed";
        job.approval = null;
        job.question = null;
        job.summary = "Cancelled on R1";
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        sendBridge({ type: "job_cancel", job_id: msg.job_id });
        broadcastAgentState();
        break;
      }
      case "agent_retry": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        enqueueAgentJob(job.prompt, job.worker, job.workspace, job.job_id, "R1 retry");
        break;
      }
      case "agent_answer": {
        const job = vault.getJob(msg.job_id);
        if (!job || !job.question || job.question.question_id !== msg.question_id) break;
        job.question = null;
        job.status = "running";
        job.summary = `Answered on R1: ${msg.answer.slice(0, 80)}`;
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        sendBridge({
          type: "job_question_answer",
          job_id: msg.job_id,
          question_id: msg.question_id,
          answer: msg.answer,
        });
        broadcastAgentState();
        break;
      }
      case "agent_followup": {
        const parent = vault.getJob(msg.parent_job_id);
        const contextPrompt = parent
          ? `Follow-up to previous task ("${parent.prompt.slice(0, 120)}"): ${msg.prompt}`
          : msg.prompt;
        enqueueAgentJob(contextPrompt, parent?.worker || "default", parent?.workspace, msg.parent_job_id, "R1 follow-up");
        break;
      }
    }
  });

  ws.on("close", () => {
    if (deviceWs === ws) {
      deviceWs = null;
      handsFreeCall.stop(false);
      museCall.hangup();
      // Nobody is left to hear these turns, and a turn whose turn_end never
      // arrives would otherwise stay registered forever.
      for (const turn of [...activeTurns.values()]) cancelAndDropTurn(turn, "device disconnected");
    }
    // Every device socket, current or already replaced, gives back its in-flight pushes.
    pushQueue.release(ws);
    console.log("[gateway] R1 device disconnected");
  });
}

function handleBridgeSocket(ws: WebSocket): void {
  startHeartbeat(ws, "Mac bridge");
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
        bridgeHostname = msg.hostname || "";
        bridgeWorkspaces = Array.isArray(msg.workspaces) ? msg.workspaces : [];
        bridgeWorkers = Array.isArray(msg.workers) ? msg.workers : [];
        console.log(`[gateway] bridge hello from ${msg.hostname} (workspaces=${bridgeWorkspaces.join(",")}, workers=${bridgeWorkers.join(",")})`);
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
          kind: "tool",
        };
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        broadcastAgentState();
        // Buzz R1 so owner notices approval request in pocket
        sendDevice({
          type: "r1_skill_invoke",
          call_id: `apr_buzz_${msg.approval_id}`,
          skill: "r1.buzz",
          params: { pattern: "double" },
        });
        break;
      }
      case "job_question": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        job.status = "awaiting_answer";
        job.summary = `Question: ${msg.prompt.slice(0, 120)}`;
        job.question = {
          question_id: msg.question_id,
          prompt: msg.prompt,
          options: msg.options,
          requested_at: new Date().toISOString(),
        };
        job.updated_at = new Date().toISOString();
        vault.upsertJob(job);
        broadcastAgentState();
        sendDevice({
          type: "r1_skill_invoke",
          call_id: `q_buzz_${msg.question_id}`,
          skill: "r1.buzz",
          params: { pattern: "double" },
        });
        break;
      }
      case "job_complete": {
        const job = vault.getJob(msg.job_id);
        if (!job) break;
        job.status = msg.status;
        job.summary = msg.result.slice(0, 280);
        job.result_full = msg.result.slice(0, 16000);
        job.approval = null;
        job.question = null;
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

server.on("close", () => {
  proactivePulse.stop();
});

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
