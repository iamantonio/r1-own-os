import type { EdisonEmotion } from "../../shared/protocol.js";
import { parseChecklist, type VaultStore } from "./vault.js";

export type BriefProp = "none" | "umbrella" | "laptop" | "notetaker";

export interface PersonalBriefing {
  tag: string;
  title: string;
  body: string;
  spoken: string;
  emotion: EdisonEmotion;
  prop: BriefProp;
}

export interface BuildBriefingDeps {
  vault: VaultStore;
  museName: string;
  museConnected: boolean;
  macBridgeOnline: boolean;
  timeZone: string;
  reason?: "manual" | "morning" | "catchup";
  now?: Date;
}

const DAY_MS = 24 * 60 * 60_000;

function localHour(now: Date, timeZone: string): number {
  try {
    const parts = new Intl.DateTimeFormat("en-US", {
      timeZone,
      hour: "numeric",
      hour12: false,
    }).formatToParts(now);
    const raw = parts.find((p) => p.type === "hour")?.value;
    if (raw !== undefined) {
      const n = Number.parseInt(raw, 10);
      if (Number.isFinite(n)) return n % 24;
    }
  } catch {
    // Fall back to UTC if timeZone is unrecognized.
  }
  return now.getUTCHours();
}

function clip(text: string, maxLen: number): string {
  const clean = text.replace(/\s+/g, " ").trim();
  if (clean.length <= maxLen) return clean;
  return `${clean.slice(0, Math.max(1, maxLen - 1)).trimEnd()}…`;
}

function plural(n: number, singular: string, pluralForm = `${singular}s`): string {
  return n === 1 ? singular : pluralForm;
}

export function buildPersonalBriefing(deps: BuildBriefingDeps): PersonalBriefing {
  const now = deps.now ?? new Date();
  const nowMs = now.getTime();
  const cutoffMs = nowMs - DAY_MS;
  const hour = localHour(now, deps.timeZone);

  let tag: string;
  let title: string;
  let greeting: string;
  if (deps.reason === "catchup") {
    tag = "WELCOME BACK";
    title = "Welcome Back";
    greeting = "Welcome back.";
  } else if (hour >= 5 && hour <= 11) {
    tag = "MORNING BRIEF";
    title = "Morning Brief";
    greeting = "Good morning.";
  } else if (hour >= 12 && hour <= 16) {
    tag = "AFTERNOON PULSE";
    title = "Afternoon Pulse";
    greeting = "Good afternoon.";
  } else {
    tag = "EVENING RECAP";
    title = "Evening Recap";
    greeting = "Good evening.";
  }

  // Open checklist items across vault "lists" folder.
  const listNotes = deps.vault.listNotes({ folder: "lists", limit: 30 });
  const openTodos: string[] = [];
  for (const note of listNotes) {
    const items = note.checklist ?? parseChecklist(note.body);
    for (const item of items) {
      if (!item.checked && item.text.trim()) {
        openTodos.push(item.text.trim());
      }
    }
  }
  const totalOpenTodos = openTodos.length;
  const topTodos = openTodos.slice(0, 3);

  // Recent memos & vision captures in the last 24 hours.
  const recentMemos = deps.vault
    .listNotes({ folder: "memos", limit: 30 })
    .filter((n) => {
      const t = Date.parse(n.createdAt);
      return Number.isFinite(t) && t >= cutoffMs;
    });
  const recentVision = deps.vault
    .listNotes({ folder: "vision", limit: 30 })
    .filter((n) => {
      const t = Date.parse(n.createdAt);
      return Number.isFinite(t) && t >= cutoffMs;
    });
  const recentCaptures = [...recentMemos, ...recentVision].sort(
    (a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt)
  );
  const latestCaptureTitle = recentCaptures[0]?.title?.trim() || "";

  // Recent or actionable Mac agent jobs.
  const jobs = deps.vault.listJobs(10);
  const awaitingJobs = jobs.filter(
    (j) => j.status === "awaiting_approval" || j.status === "awaiting_answer"
  );
  const recentDoneJobs = jobs.filter((j) => {
    if (j.status !== "done") return false;
    const t = Date.parse(j.updated_at);
    return Number.isFinite(t) && t >= cutoffMs;
  });
  const recentFailedJobs = jobs.filter((j) => {
    if (j.status !== "failed") return false;
    const t = Date.parse(j.updated_at);
    return Number.isFinite(t) && t >= cutoffMs;
  });

  const hasRelevantJob =
    awaitingJobs.length > 0 || recentDoneJobs.length > 0 || recentFailedJobs.length > 0;

  // Prop & emotion selection.
  const prop: BriefProp = hasRelevantJob
    ? "laptop"
    : totalOpenTodos > 0 || recentCaptures.length > 0
      ? "notetaker"
      : "none";

  const isMorning = hour >= 5 && hour <= 11;
  const emotion: EdisonEmotion =
    awaitingJobs.length > 0
      ? "focused"
      : recentDoneJobs.length > 0 || (isMorning && recentFailedJobs.length === 0)
        ? "happy"
        : "neutral";

  // Glanceable 3-6 short lines for the 480x640 R1 card.
  const lines: string[] = [];

  if (awaitingJobs.length > 0) {
    const first = awaitingJobs[0];
    const action = first.status === "awaiting_approval" ? "needs approval" : "needs answer";
    const desc = clip(first.summary || first.prompt, 40);
    lines.push(`${awaitingJobs.length} Mac ${plural(awaitingJobs.length, "job")} ${action}: ${desc}`);
  }
  if (recentDoneJobs.length > 0) {
    const desc = clip(recentDoneJobs[0].summary || recentDoneJobs[0].prompt, 40);
    lines.push(`${recentDoneJobs.length} Mac ${plural(recentDoneJobs.length, "job")} done: ${desc}`);
  }
  if (recentFailedJobs.length > 0) {
    const desc = clip(recentFailedJobs[0].summary || recentFailedJobs[0].prompt, 40);
    lines.push(`${recentFailedJobs.length} Mac ${plural(recentFailedJobs.length, "job")} failed: ${desc}`);
  }

  if (totalOpenTodos > 0) {
    const reserveForCaptures = recentCaptures.length > 0 ? 1 : 0;
    const maxLinesBeforeCaptures = 6 - reserveForCaptures;
    const more = totalOpenTodos > topTodos.length ? ` (+${totalOpenTodos - topTodos.length} more)` : "";
    if (lines.length < maxLinesBeforeCaptures) {
      lines.push(`Open tasks (${totalOpenTodos})${more}:`);
    }
    for (const todo of topTodos) {
      if (lines.length >= maxLinesBeforeCaptures) break;
      lines.push(`• ${clip(todo, 46)}`);
    }
  }

  if (recentCaptures.length > 0 && lines.length < 6) {
    const latest = latestCaptureTitle ? ` — ${clip(latestCaptureTitle, 34)}` : "";
    lines.push(
      `${recentCaptures.length} ${plural(recentCaptures.length, "capture")} in 24h${latest}`
    );
  }

  const isEmpty = lines.length === 0;
  if (isEmpty) {
    lines.push("All clear — nothing urgent in your vault.");
  }

  const body = lines.slice(0, 6).join("\n");

  // Natural 1-2 sentence spoken summary (<= 220 chars).
  let spoken: string;
  if (isEmpty) {
    spoken = `${greeting} All clear — nothing urgent in your vault.`;
  } else {
    const clauses: string[] = [];
    if (awaitingJobs.length > 0) {
      clauses.push(
        `${awaitingJobs.length} Mac ${plural(awaitingJobs.length, "job")} ${
          awaitingJobs.length === 1 ? "is" : "are"
        } waiting for your input`
      );
    } else if (recentDoneJobs.length > 0) {
      clauses.push(`${recentDoneJobs.length} Mac ${plural(recentDoneJobs.length, "job")} finished`);
    } else if (recentFailedJobs.length > 0) {
      clauses.push(`${recentFailedJobs.length} Mac ${plural(recentFailedJobs.length, "job")} failed`);
    }

    if (totalOpenTodos > 0) {
      const firstTodo = clip(topTodos[0], 38);
      clauses.push(
        `${totalOpenTodos} open ${plural(totalOpenTodos, "task")}, starting with ${firstTodo}`
      );
    }

    if (recentCaptures.length > 0) {
      clauses.push(
        `${recentCaptures.length} new ${plural(recentCaptures.length, "capture")} in the last day`
      );
    }

    const joined =
      clauses.length === 1
        ? `${clauses[0]}.`
        : clauses.length === 2
          ? `${clauses[0]}, and ${clauses[1]}.`
          : `${clauses[0]}, ${clauses[1]}, and ${clauses[2]}.`;

    spoken = clip(`${greeting} You have ${joined}`, 220);
  }

  return {
    tag,
    title,
    body,
    spoken,
    emotion,
    prop,
  };
}
