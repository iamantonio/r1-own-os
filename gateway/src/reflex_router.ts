import type { DeviceTelemetry, EdisonEmotion, EngineChoice, R1Mode } from "../../shared/protocol.js";
import type { PersonalBriefing } from "./briefing.js";
import type { HabitCadence, LifeOsStore } from "./life_os.js";

export type TurnRoute = "local_fast" | "muse_deep";

const LOCAL_HARDWARE_RE =
  /\b(set (?:a )?timer|(?:cancel|stop|clear) (?:all |my |the )?timers?|(?:hour|hr|minute|min|second|sec)s?[-\s]+timer|remind me in \d|(?:set|change|adjust|mute|unmute|speaker|r1)\s+(?:the\s+)?volume|volume\s+(?:up|down|to\s+\d+|\d+\s*%)|turn (?:up|down) (?:the )?(?:volume|sound|speaker)|turn (?:the )?(?:volume|sound|speaker) (?:up|down))\b/i;

const LOCAL_VAULT_RE =
  /\b(my vault|my notes?|voice memo|grocery|groceries|shopping list|todo list|to-do|checklist|daily digest|remember that|save (?:this )?note)\b/i;

const LOCAL_MAC_AGENT_RE =
  /\b(mac agent|mac bridge|claude code|antigravity|codex|in my repo|run tests on my mac)\b/i;

const LOCAL_TIME_DATE_RE =
  /\b(what time is it|what(?:'s| is) the (?:current )?time|what(?:'s| is) (?:today'?s )?date|what day is (?:it|today))\b/i;

const LOCAL_LIFE_OS_RE =
  /\b(my tasks?|task list|add .+ to (?:(?:my|the) )?(?:tasks?|to-?dos?(?: list)?|priorities|list)|(?:complete|check off) (?:task )?.+|mark .+ (?:as )?done|track (?:a )?(?:(?:daily|weekday) )?.+ habit|add .+ to (?:my )?(?:(?:daily|weekday) )?habits?|(?:check ?in|log) (?:(?:my|the) )?(?:habit )?.+|my habits?|habit streak|my goals?|update (?:my )?goal|start (?:a )?(?:\d+[-\s]*(?:min|mins|minute|minutes)[-\s]+)?(?:focus(?: session| block)?|pomodoro)|(?:stop|end|cancel|finish) (?:(?:my|the) )?(?:focus|pomodoro)|my briefing|daily briefing|morning briefing|brief me|my priorities|battery (?:level|status|percentage)|device status|system status)\b/i;

const NON_VISUAL_NOUN_RE =
  "(?:articles?|emails?|messages?|texts?|notes?|memos?|lists?|files?|folders?|director(?:y|ies)|repos?|repositor(?:y|ies)|code|functions?|prs?|pull requests?|commits?|branch(?:es)?|issues?|tickets?|logs?|errors?|stack ?traces?|links?|urls?|websites?|webpages?|blogs?|posts?|tweets?|threads?|summar(?:y|ies)|digests?|transcripts?|tasks?|habits?|goals?|jobs?|songs?|lyrics?|concepts?|words?|phrases?|quotes?|networks?|ports?|inbox)";

export const VISION_TRIGGER_RE = new RegExp(
  `^(?![\\s\\S]*(?:https?:\\/\\/|\\bin (?:my |the )?(?:vault|notes?|memos?|lists?|repo|repository|inbox|emails?|tasks?|logs?|code)\\b|\\b(?:i|we) (?:saved|wrote|recorded|bookmarked|sent|received|queued|archived)\\b))` +
    `[\\s\\S]*\\b(?:` +
    `what (?:am i|are we) looking at|` +
    `what do you see(?: here| in front of (?:me|you))?|` +
    `(?<!\\b(?:if|when)\\s+(?:you|we)\\s+)(?:take a )?look at this(?!\\s+(?:${NON_VISUAL_NOUN_RE}|historically|mathematically|philosophically|objectively|way|angle|perspective)\\b)|` +
    `what(?: is|'s) this(?!\\s+(?:${NON_VISUAL_NOUN_RE}|mean|called|supposed to|all about|about)\\b)|` +
    `(?<!\\b(?:i|we|he|she|they|already|just|never|ever|i've|we've)\\s+)(?<!\\b(?:have|did|had)\\s+you\\s+)read this(?!\\s+(?:back\\b|aloud\\b|out loud\\b|${NON_VISUAL_NOUN_RE}\\b))|` +
    `scan this(?!\\s+${NON_VISUAL_NOUN_RE}\\b)` +
    `)\\b`,
  "i"
);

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
      LOCAL_TIME_DATE_RE.test(text) ||
      LOCAL_LIFE_OS_RE.test(text))
  ) {
    return "local_fast";
  }

  return "muse_deep";
}

export interface InstantReflexContext {
  timeZone: string;
  now?: Date;
  lifeOs: LifeOsStore;
  telemetry?: (DeviceTelemetry & { updated_at?: string }) | null;
  macBridgeOnline: boolean;
  setTimer?: (
    label: string,
    durationSec: number
  ) => { id: string; label: string; duration_sec: number; fire_at_ms: number };
  cancelTimer?: (id?: string) => { cancelled: boolean };
  buildBriefing?: (reason?: "manual" | "morning" | "catchup") => PersonalBriefing;
}

export interface InstantReflexResult {
  kind: "time" | "date" | "status" | "timer" | "task" | "habit" | "focus" | "briefing";
  title: string;
  spokenReply: string;
  cardBody: string;
  emotion: EdisonEmotion;
  hudMutated?: boolean;
}

const UNIT_TOKEN = "(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)";
const DURATION_PART_RE = new RegExp(
  `^(\\d+(?:\\.\\d+)?)[\\s-]*(${UNIT_TOKEN})(?:(?:\\s+and\\s+|\\s+)(\\d+(?:\\.\\d+)?)[\\s-]*(${UNIT_TOKEN}))?$`,
  "i"
);

const COMPOUND_ACTION_RE =
  /\b(?:and(?:\s+also|\s+then)?|then|also)\s+(?:set|start|stop|cancel|clear|add|complete|finish|check|track|log|remind|tell|ask|search|run|queue|send|open|read|save|remember)\b/i;

function unitMultiplierSeconds(unitStr: string): number {
  const u = unitStr.toLowerCase();
  if (u.startsWith("h")) return 3600;
  if (u.startsWith("m")) return 60;
  return 1;
}

function parseDurationSeconds(amountStr: string, unitStr: string): number {
  const amount = Number.parseFloat(amountStr);
  if (!Number.isFinite(amount) || amount <= 0) return 0;
  return Math.round(amount * unitMultiplierSeconds(unitStr));
}

function parseCompoundDurationSeconds(expr: string): number {
  const m = expr.trim().match(DURATION_PART_RE);
  if (!m) return 0;
  let total = parseDurationSeconds(m[1], m[2]);
  if (m[3] && m[4]) {
    total += parseDurationSeconds(m[3], m[4]);
  }
  return total;
}

function formatDurationHuman(seconds: number): string {
  if (seconds >= 3600) {
    const h = Math.floor(seconds / 3600);
    const rem = seconds % 3600;
    const hPart = `${h} ${h === 1 ? "hour" : "hours"}`;
    if (rem === 0) return hPart;
    if (rem % 60 === 0) {
      const m = rem / 60;
      return `${hPart} and ${m} ${m === 1 ? "minute" : "minutes"}`;
    }
  }
  if (seconds >= 60 && seconds % 60 === 0) {
    const m = seconds / 60;
    return `${m} ${m === 1 ? "minute" : "minutes"}`;
  }
  return `${seconds} ${seconds === 1 ? "second" : "seconds"}`;
}

function stripQuotes(s: string): string {
  return s.trim().replace(/^(?:["'“”‘’]+)|(?:["'“”‘’]+)$/g, "").trim();
}

/**
 * Layer 1 — Instant Local Reflexes (<100ms, zero LLM call).
 * Returns null if the utterance is conversational, ambiguous, multi-intent, or needs LLM reasoning.
 */
export function matchInstantReflex(
  transcript: string,
  ctx: InstantReflexContext
): InstantReflexResult | null {
  const raw = (transcript || "").trim();
  if (!raw) return null;
  const clean = raw
    .replace(/[.?!]+$/, "")
    .trim()
    .replace(/^(?:(?:hey|hi|ok|okay|yo)\s+)?(?:(?:jarvis|edison)\s*[,:]?\s*)/i, "")
    .replace(/^please\s+/i, "")
    .replace(/\s*,?\s+please$/i, "")
    .trim();
  if (!clean) return null;

  // Never hijack multi-step compound utterances; let the LLM tool loop execute all parts.
  if (COMPOUND_ACTION_RE.test(clean)) {
    return null;
  }

  const now = ctx.now ?? new Date();
  const nowMs = now.getTime();

  // 1. Time (strict local clock requests; "what time is it in Tokyo" goes to LLM)
  if (
    /^(?:what(?:'?s| is) the (?:current )?time|what time is it(?: right now| now)?|current time|tell me the time)$/i.test(
      clean
    )
  ) {
    const formatted = new Intl.DateTimeFormat("en-US", {
      timeZone: ctx.timeZone,
      hour: "numeric",
      minute: "2-digit",
    }).format(now);
    const reply = `It's ${formatted}.`;
    return {
      kind: "time",
      title: "Current Time",
      spokenReply: reply,
      cardBody: `${formatted} (${ctx.timeZone})`,
      emotion: "neutral",
    };
  }

  // 2. Date
  if (
    /^(?:what(?:'?s| is) (?:today'?s )?date(?: today)?|what day(?: of the week)? is (?:it|today))$/i.test(
      clean
    )
  ) {
    const formatted = new Intl.DateTimeFormat("en-US", {
      timeZone: ctx.timeZone,
      weekday: "long",
      month: "long",
      day: "numeric",
      year: "numeric",
    }).format(now);
    const reply = `Today is ${formatted}.`;
    return {
      kind: "date",
      title: "Today's Date",
      spokenReply: reply,
      cardBody: formatted,
      emotion: "neutral",
    };
  }

  // 3. Device / System Status
  if (
    /^(?:what(?:'?s| is) (?:my |the )?battery(?:\s+(?:level|status|percentage|pct|at))?|how(?:'?s| is) (?:my |the )?battery|how much battery do i have|battery (?:level|status|percentage)|device status|system status|is my mac(?:\s+bridge)? (?:online|connected))$/i.test(
      clean
    )
  ) {
    const tel = ctx.telemetry;
    const parts: string[] = [];
    if (tel && tel.battery_pct >= 0) {
      parts.push(`Battery is at ${tel.battery_pct}%${tel.charging ? " and charging" : ""}`);
    } else {
      parts.push("Battery telemetry isn't reported yet");
    }
    if (tel && typeof tel.wifi_rssi === "number") {
      parts.push(`Wi-Fi signal is ${tel.wifi_rssi} dBm`);
    }
    parts.push(`Mac bridge is ${ctx.macBridgeOnline ? "online" : "offline"}`);
    const reply = `${parts.join(". ")}.`;
    return {
      kind: "status",
      title: "Device Status",
      spokenReply: reply,
      cardBody: parts.join("\n"),
      emotion: "neutral",
    };
  }

  // 4. Cancel Timer
  if (/^(?:cancel|stop|clear)(?:\s+(?:all|my|the))?\s+timers?$/i.test(clean)) {
    ctx.cancelTimer?.();
    ctx.lifeOs.cancelTimer();
    const reply = "Timers cancelled.";
    return {
      kind: "timer",
      title: "Timer Cancelled",
      spokenReply: reply,
      cardBody: reply,
      emotion: "neutral",
      hudMutated: true,
    };
  }

  // 5. Set Timer / Remind me in X
  {
    let secs = 0;
    let label = "Timer";
    let isReminder = false;

    const durPattern = `(\\d+(?:\\.\\d+)?[\\s-]*${UNIT_TOKEN}(?:(?:\\s+and\\s+|\\s+)\\d+(?:\\.\\d+)?[\\s-]*${UNIT_TOKEN})?)`;
    // "set a 90 second timer" / "set a 90-second timer" / "set a 1 minute 30 second pasta timer" / "set a 10 minute timer for pasta"
    const m1 = clean.match(
      new RegExp(
        `^(?:set|start) (?:a |an )?${durPattern}\\s+(?:(.+?)\\s+)?timer(?:\\s+(?:for|called|named)\\s+(.+))?$`,
        "i"
      )
    );
    // "set a timer for 90 seconds" / "set timer for 1 hour and 30 minutes for laundry"
    const m2 = clean.match(
      new RegExp(
        `^(?:set|start) (?:a )?timer for ${durPattern}(?:\\s+(?:for|called|named)\\s+(.+))?$`,
        "i"
      )
    );
    // "remind me in 20 minutes to call Alex"
    const m3 = clean.match(
      new RegExp(`^remind me in ${durPattern}\\s+(?:to\\s+)?(.+)$`, "i")
    );

    let rejected = false;
    if (m1) {
      const preLabel = (m1[2] || "").trim();
      const postLabel = (m1[3] || "").trim();
      // Reject if preLabel swallowed a second timer or conditional clause
      if (preLabel && (/\btimers?\b/i.test(preLabel) || /\b(?:if|when|unless)\b/i.test(preLabel))) {
        rejected = true;
      } else {
        secs = parseCompoundDurationSeconds(m1[1]);
        label = stripQuotes(preLabel || postLabel || "Timer") || "Timer";
      }
    } else if (m2) {
      secs = parseCompoundDurationSeconds(m2[1]);
      label = stripQuotes(m2[2] || "Timer") || "Timer";
    } else if (m3) {
      const remTarget = m3[2].trim();
      // Conversational / conditional questions ("remind me in 10 minutes what my next meeting is" / "... if it rains") go to LLM
      if (/^(?:if|whether|what|why|how|where|who|when)\b/i.test(remTarget) || /\b(?:if it|when it|unless)\b/i.test(remTarget)) {
        rejected = true;
      } else {
        secs = parseCompoundDurationSeconds(m3[1]);
        label = stripQuotes(remTarget) || "Reminder";
        isReminder = true;
      }
    }

    if (!rejected && secs >= 1 && secs <= 86400) {
      const cleanLabel = label.slice(0, 48) || "Timer";
      const timer = ctx.setTimer
        ? ctx.setTimer(cleanLabel, secs)
        : {
            id: `tmr_local_${nowMs}`,
            label: cleanLabel,
            duration_sec: secs,
            fire_at_ms: nowMs + secs * 1000,
          };
      ctx.lifeOs.trackTimer(timer);
      const human = formatDurationHuman(secs);
      const reply = isReminder
        ? `Reminder set for ${human}: ${cleanLabel}.`
        : cleanLabel.toLowerCase() === "timer"
          ? `Timer set for ${human}.`
          : `Set a timer for ${human} for ${cleanLabel}.`;
      return {
        kind: "timer",
        title: `Timer · ${cleanLabel}`,
        spokenReply: reply,
        cardBody: `${cleanLabel} — ${human}`,
        emotion: "happy",
        hudMutated: true,
      };
    }
  }

  // 6. Focus / Pomodoro Start & Stop
  if (/^(?:stop|end|cancel|finish)(?:\s+(?:my|the))?\s+(?:focus(?:\s+(?:session|block))?|pomodoro(?:\s+session)?)$/i.test(clean)) {
    const stopped = ctx.lifeOs.stopFocus("cancelled", nowMs);
    const focusTimerIds = ctx.lifeOs.cancelFocusTimers(nowMs);
    for (const tid of focusTimerIds) {
      ctx.cancelTimer?.(tid);
    }
    const reply = stopped
      ? `Stopped your focus session on ${stopped.label}.`
      : "No active focus session right now.";
    return {
      kind: "focus",
      title: "Focus Stopped",
      spokenReply: reply,
      cardBody: reply,
      emotion: "neutral",
      hudMutated: Boolean(stopped) || focusTimerIds.length > 0,
    };
  }

  {
    // Form A: "start a 15 minute focus on design" / "start a 15-minute focus block on design" / "start focus"
    const fmLead = clean.match(
      /^start (?:a |an )?(?:(\d+)[-\s]*(?:min|mins|minute|minutes)[-\s]+)?(?:focus(?:\s+(?:session|block))?|pomodoro(?:\s+session)?)(?:\s+for\s+(\d+)[-\s]*(?:min|mins|minute|minutes))?(?:\s+(?:on|for)\s+(.+?))?(?:\s+for\s+(\d+)[-\s]*(?:min|mins|minute|minutes))?$/i
    );
    if (fmLead) {
      const rawMins = fmLead[1] || fmLead[2] || fmLead[4];
      const rawTopic = (fmLead[3] || "").trim();
      // Guard against "for 15 minutes" accidentally landing in rawTopic
      const topicIsDuration = /^\d+[-\s]*(?:min|mins|minute|minutes|hr|hrs|hour|hours|sec|secs|second|seconds)$/i.test(
        rawTopic
      );
      const minsFromTopic = topicIsDuration ? Number.parseInt(rawTopic, 10) : NaN;
      const parsedMins = rawMins
        ? Number.parseInt(rawMins, 10)
        : Number.isFinite(minsFromTopic)
          ? minsFromTopic
          : 25;
      const mins = Math.max(1, Math.min(240, parsedMins));
      const secs = mins * 60;
      const label = (topicIsDuration ? "Deep Focus" : stripQuotes(rawTopic) || "Deep Focus").slice(0, 48);
      const session = ctx.lifeOs.startFocus(label, secs, nowMs);
      if (ctx.setTimer) {
        const t = ctx.setTimer(`Focus: ${label}`, secs);
        ctx.lifeOs.trackTimer(t);
      }
      const reply = `Started a ${mins}-minute focus block on ${session.label}. Stay locked in.`;
      return {
        kind: "focus",
        title: `Focus · ${mins}m`,
        spokenReply: reply,
        cardBody: `${session.label} (${mins} min)`,
        emotion: "focused",
        hudMutated: true,
      };
    }
  }

  // 7. Quick Task Add ("add buy milk to my list" / "add review PR to my tasks" / "add X to my to-do list")
  //    Note: named vault checklists like "add oat milk to my grocery list" intentionally do NOT match here
  //    so they route to Vault's `vault_append` checklist tool.
  {
    const tm = clean.match(
      /^add\s+(.+?)\s+to\s+(?:(?:my|the)\s+)?(?:tasks?|to-?dos?(?:\s+list)?|task\s+list|priorities|list)$/i
    );
    if (tm && tm[1].trim()) {
      const rawTitle = stripQuotes(tm[1]);
      // Let LLM parse explicit deadlines/times ("due Friday", "tomorrow at 9am") via `task_manage`
      const hasComplexSchedule =
        /\b(?:due\s+\S+|tomorrow|tonight|next\s+(?:week|monday|tuesday|wednesday|thursday|friday|saturday|sunday)|at\s+\d{1,2}(?::\d{2})?\s*(?:am|pm))\b/i.test(
          rawTitle
        );
      if (rawTitle && !hasComplexSchedule) {
        const task = ctx.lifeOs.addTask({ title: rawTitle, now });
        const reply = `Added ${task.title} to your tasks.`;
        return {
          kind: "task",
          title: "Task Added",
          spokenReply: reply,
          cardBody: `• ${task.title}`,
          emotion: "happy",
          hudMutated: true,
        };
      }
    }
  }

  // 8. Quick Task Complete ("complete buy milk", "mark buy milk as done", "check off buy milk")
  {
    const cm1 = clean.match(/^(?:complete|finish|check off)\s+(?:(?:my|the)\s+)?(?:task\s+)?(.+?)(?:\s+task)?$/i);
    const cm2 = clean.match(
      /^mark\s+(?:done\s+(.+)|(?:(?:my|the)\s+)?(?:task\s+)?(.+?)\s+(?:as\s+)?(?:done|complete|completed))$/i
    );
    const candidate = stripQuotes(cm1?.[1] || cm2?.[1] || cm2?.[2] || "");
    const looksConversational =
      candidate.length < 2 ||
      candidate.length > 64 ||
      candidate.includes(":") ||
      /^(?:this|that|it|me|a|an|my\s+thought|the\s+following|writing|reading|speaking|talking|explaining)\b/i.test(
        candidate
      ) ||
      /\b(?:sentence|paragraph|quote|story|poem|joke|lyrics|thought|for me)\b/i.test(candidate);

    if (candidate && !looksConversational) {
      const done = ctx.lifeOs.completeTask(candidate, now);
      if (done) {
        const reply = `Checked off ${done.title}.`;
        return {
          kind: "task",
          title: "Task Complete",
          spokenReply: reply,
          cardBody: `✓ ${done.title}`,
          emotion: "happy",
          hudMutated: true,
        };
      }
    }
  }

  // 9. Quick Habit Track / Add ("track daily meditation habit", "add workout to my habits")
  {
    const ha1 = clean.match(/^track\s+(?:a\s+)?(?:(daily|weekday)\s+)?(.+?)\s+habit$/i);
    const ha2 = clean.match(
      /^add\s+(?:a\s+)?(?:(daily|weekday)\s+)?(.+?)\s+to\s+(?:my\s+)?(?:(daily|weekday)\s+)?habits?$/i
    );
    const rawHabitName = stripQuotes(ha1?.[2] || ha2?.[2] || "");
    const rawCadence = (ha1?.[1] || ha2?.[1] || ha2?.[3] || "daily").toLowerCase();
    if (rawHabitName && rawHabitName.length >= 2 && rawHabitName.length <= 48) {
      const cadence: HabitCadence = rawCadence === "weekday" ? "weekday" : "daily";
      const habit = ctx.lifeOs.addHabit({ name: rawHabitName, cadence, now });
      const reply = `Tracking ${habit.name} as a ${habit.cadence} habit.`;
      return {
        kind: "habit",
        title: "Habit Tracked",
        spokenReply: reply,
        cardBody: `• ${habit.name} (${habit.cadence})`,
        emotion: "happy",
        hudMutated: true,
      };
    }
  }

  // 10. Quick Habit Check-in ("check in workout", "log habit meditate")
  {
    const hm = clean.match(
      /^(?:check\s*in|checked\s*in|log\s+habit|done\s+with)\s+(?:(?:my|the)\s+)?(?:habit\s+)?(.+?)(?:\s+habit)?$/i
    );
    if (hm && hm[1].trim()) {
      const query = stripQuotes(hm[1]);
      // Reject "check in on my Mac agent", "check in with Sarah", "check in for my flight"
      const nonHabitPhrase =
        query.length < 2 ||
        query.length > 56 ||
        /^(?:on|with|to|at|for|into)\b/i.test(query) ||
        /\b(?:flight|hotel|airport|agent|job|deploy|build|server)\b/i.test(query);

      if (!nonHabitPhrase) {
        const existing = ctx.lifeOs.findHabit(query, now);
        if (existing) {
          const res = ctx.lifeOs.checkinHabit(existing.id, now)!;
          const reply = res.alreadyDone
            ? `${res.habit.name} is already checked in today at a ${res.habit.streak}-day streak.`
            : `Checked in ${res.habit.name}. You're on a ${res.habit.streak}-day streak.`;
          return {
            kind: "habit",
            title: "Habit Check-in",
            spokenReply: reply,
            cardBody: `✓ ${res.habit.name} · ${res.habit.streak}d streak`,
            emotion: "happy",
            hudMutated: !res.alreadyDone,
          };
        }
      }
    }
  }

  // 11. Quick Briefing
  if (
    /^(?:give me (?:my |a )?briefing|daily briefing|morning briefing|brief me|what are my priorities|my briefing)$/i.test(
      clean
    ) &&
    ctx.buildBriefing
  ) {
    const brief = ctx.buildBriefing("manual");
    return {
      kind: "briefing",
      title: brief.title,
      spokenReply: brief.spoken,
      cardBody: brief.body,
      emotion: brief.emotion,
    };
  }

  return null;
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
