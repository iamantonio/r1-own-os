import type { EngineChoice, R1Mode } from "../../shared/protocol.js";

export type TurnRoute = "local_fast" | "muse_deep";

const LOCAL_HARDWARE_RE =
  /\b(set (a )?timer|cancel timer|stop timer|minute timer|second timer|remind me in|volume|turn (up|down))\b/i;

const LOCAL_VAULT_RE =
  /\b(my vault|my notes?|voice memo|grocery|groceries|shopping list|todo list|to-do|checklist|daily digest|remember that|save (this )?note)\b/i;

const LOCAL_MAC_AGENT_RE =
  /\b(mac agent|mac bridge|claude code|antigravity|codex|in my repo|run tests on my mac)\b/i;

const LOCAL_TIME_DATE_RE = /\b(what time is it|what'?s today'?s date)\b/i;

export function classifyAutoRoute(opts: {
  transcript: string;
  mode: R1Mode;
  activeEngine: EngineChoice;
  musePaired: boolean;
  museConnected: boolean;
  hasImage: boolean;
}): TurnRoute {
  if (opts.mode !== "ask" && opts.mode !== "see") return "local_fast";
  if (opts.activeEngine === "gemini" || opts.activeEngine === "live" || !opts.musePaired) {
    return "local_fast";
  }
  if (opts.activeEngine === "edison") return "muse_deep";

  // "auto" mode
  if (!opts.museConnected) return "local_fast";

  const text = (opts.transcript || "").trim();
  if (
    text &&
    (LOCAL_HARDWARE_RE.test(text) ||
      LOCAL_VAULT_RE.test(text) ||
      LOCAL_MAC_AGENT_RE.test(text) ||
      LOCAL_TIME_DATE_RE.test(text))
  ) {
    return "local_fast";
  }

  return "muse_deep";
}

const THINKING_CUES = [
  "One sec, checking on that.",
  "Give me a moment to look.",
  "Let me check that for you.",
  "On it, just a second.",
  "Looking into that now.",
  "Hold on, checking now.",
];

export function pickThinkingCue(transcript: string, museName = "Edison"): string {
  const clean = (transcript || "").trim();
  const seed = `${clean}|${museName}`;
  let hash = 2166136261;
  for (let i = 0; i < seed.length; i++) {
    hash ^= seed.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  const idx = (hash >>> 0) % THINKING_CUES.length;
  return THINKING_CUES[idx];
}
