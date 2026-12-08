import type { EdisonEmotion, HudInsight } from "../../shared/protocol.js";
import type { PersonalBriefing } from "./briefing.js";
import { getLocalHourMinute, type LifeOsStore } from "./life_os.js";

export interface PulsePushPayload {
  id: string;
  source: string;
  title: string;
  body: string;
  spokenText: string;
  emotion: EdisonEmotion;
  prop?: "none" | "umbrella" | "laptop" | "notetaker";
  speak: boolean;
}

export interface ProactivePulseDeps {
  lifeOs: LifeOsStore;
  timeZone: string;
  sourceName?: string;
  buildBriefing: (reason: "morning" | "manual" | "catchup", now: Date) => PersonalBriefing;
  generateDailyDigest?: (dateKey: string) => Promise<unknown>;
  onPush: (payload: PulsePushPayload) => void;
  onHudUpdate: (insight: HudInsight | null) => void;
  nowFn?: () => Date;
  intervalMs?: number;
}

export function isQuietHours(now: Date, timeZone: string): boolean {
  const { hour, minute } = getLocalHourMinute(now, timeZone);
  const mins = hour * 60 + minute;
  // Quiet hours: 22:30 (1350) through 06:59 (419)
  return mins >= 22 * 60 + 30 || mins < 7 * 60;
}

const META_MORNING_DAY = "pulse_morning_day";
const META_AFTERNOON_DAY = "pulse_afternoon_day";
const META_STREAK_OVERDUE_MS = "pulse_streak_overdue_ms";
const META_EVENING_DAY = "pulse_evening_day";
const META_LATEST_INSIGHT = "pulse_latest_insight";

export class ProactivePulseScheduler {
  private readonly deps: ProactivePulseDeps;
  private readonly nowFn: () => Date;
  private readonly intervalMs: number;
  private timer: NodeJS.Timeout | null = null;
  private tickInFlight = false;

  private lastMorningBriefDay = "";
  private lastAfternoonFocusDay = "";
  private lastStreakOverdueNudgeMs = 0;
  private lastEveningReflectionDay = "";
  private latestInsight: HudInsight | null = null;

  constructor(deps: ProactivePulseDeps) {
    this.deps = deps;
    this.nowFn = deps.nowFn ?? (() => new Date());
    this.intervalMs = Math.max(10_000, deps.intervalMs ?? 5 * 60_000);
    this.restorePersistedState();
  }

  private restorePersistedState(): void {
    try {
      this.lastMorningBriefDay = this.deps.lifeOs.getMeta(META_MORNING_DAY) ?? "";
      this.lastAfternoonFocusDay = this.deps.lifeOs.getMeta(META_AFTERNOON_DAY) ?? "";
      const rawMs = this.deps.lifeOs.getMeta(META_STREAK_OVERDUE_MS);
      const parsedMs = rawMs ? Number.parseInt(rawMs, 10) : 0;
      this.lastStreakOverdueNudgeMs = Number.isFinite(parsedMs) && parsedMs > 0 ? parsedMs : 0;
      this.lastEveningReflectionDay = this.deps.lifeOs.getMeta(META_EVENING_DAY) ?? "";
      const rawIns = this.deps.lifeOs.getMeta(META_LATEST_INSIGHT);
      if (rawIns) {
        const parsed = JSON.parse(rawIns) as Partial<HudInsight>;
        if (parsed && typeof parsed.id === "string" && typeof parsed.title === "string") {
          this.latestInsight = {
            id: parsed.id,
            kind: parsed.kind ?? "nudge",
            title: parsed.title,
            body: typeof parsed.body === "string" ? parsed.body : "",
            emotion: parsed.emotion ?? "neutral",
          };
        }
      }
    } catch {
      // non-fatal if db is fresh
    }
  }

  private persistMeta(key: string, value: string): void {
    try {
      this.deps.lifeOs.setMeta(key, value);
    } catch {
      // non-fatal
    }
  }

  private setLatestInsight(insight: HudInsight): void {
    this.latestInsight = insight;
    this.persistMeta(META_LATEST_INSIGHT, JSON.stringify(insight));
  }

  getLatestInsight(): HudInsight | null {
    return this.latestInsight;
  }

  isRunning(): boolean {
    return this.timer !== null;
  }

  start(): void {
    if (this.timer) return;
    const activeTimer = setInterval(() => {
      if (this.timer !== activeTimer || this.tickInFlight) return;
      void this.runIntervalTick(activeTimer);
    }, this.intervalMs);
    activeTimer.unref();
    this.timer = activeTimer;
  }

  private async runIntervalTick(ownerTimer: NodeJS.Timeout): Promise<void> {
    if (this.tickInFlight || this.timer !== ownerTimer) return;
    this.tickInFlight = true;
    try {
      await this.tickInternal(undefined, () => this.timer !== ownerTimer);
    } finally {
      this.tickInFlight = false;
    }
  }

  stop(): void {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
  }

  async tick(overrideNow?: Date): Promise<{ pushed: string[]; quiet: boolean }> {
    return this.tickInternal(overrideNow, () => false);
  }

  private async tickInternal(
    overrideNow: Date | undefined,
    isAborted: () => boolean
  ): Promise<{ pushed: string[]; quiet: boolean }> {
    const now = overrideNow ?? this.nowFn();
    const nowMs = now.getTime();
    const tz = this.deps.timeZone;
    const todayKey = this.deps.lifeOs.localDateKey(now);
    const quiet = isQuietHours(now, tz);
    const { hour, minute } = getLocalHourMinute(now, tz);
    const mins = hour * 60 + minute;
    const source = this.deps.sourceName || "Jarvis";
    const pushed: string[] = [];

    // 1. Expired Focus Sessions
    const expiredFocus = this.deps.lifeOs.expireFocusSessions(nowMs);
    if (expiredFocus.length > 0) {
      const last = expiredFocus[expiredFocus.length - 1];
      const minsDone = Math.max(1, Math.round(last.duration_sec / 60));
      const body = `Completed ${minsDone}-minute focus on "${last.label}". Ready for a quick break or next priority?`;
      this.setLatestInsight({
        id: `ins_focus_${last.id}`,
        kind: "focus",
        title: "Focus Complete",
        body,
        emotion: "happy",
      });
      this.deps.onHudUpdate(this.latestInsight);
      if (!quiet) {
        this.deps.onPush({
          id: `pulse_focus_${last.id}`,
          source,
          title: "FOCUS COMPLETE",
          body,
          spokenText: `Focus session complete on ${last.label}. Nice work — ready for a short break?`,
          emotion: "happy",
          prop: "none",
          speak: true,
        });
        pushed.push("focus_complete");
      }
    }

    // Quiet hours: silently refresh HUD only — never speak or buzz.
    if (quiet) {
      this.deps.onHudUpdate(this.latestInsight);
      return { pushed, quiet: true };
    }

    // 2. Morning Brief (07:30–09:30, 1x/day)
    if (mins >= 7 * 60 + 30 && mins <= 9 * 60 + 30 && this.lastMorningBriefDay !== todayKey) {
      this.lastMorningBriefDay = todayKey;
      this.persistMeta(META_MORNING_DAY, todayKey);
      const brief = this.deps.buildBriefing("morning", now);
      this.setLatestInsight({
        id: `ins_morning_${todayKey}`,
        kind: "brief",
        title: brief.title,
        body: brief.spoken,
        emotion: brief.emotion,
      });
      this.deps.onHudUpdate(this.latestInsight);
      this.deps.onPush({
        id: `pulse_morning_${todayKey}`,
        source,
        title: brief.tag,
        body: brief.body,
        spokenText: brief.spoken,
        emotion: brief.emotion,
        prop: brief.prop,
        speak: true,
      });
      pushed.push("morning_brief");
      return { pushed, quiet: false };
    }

    // 3. Afternoon Focus Check (13:30–15:00, 1x/day if high-pri tasks open & no active focus)
    if (mins >= 13 * 60 + 30 && mins <= 15 * 60 && this.lastAfternoonFocusDay !== todayKey) {
      const highPri = this.deps.lifeOs
        .listTasks({ status: "open", limit: 10 })
        .filter((t) => t.priority === 1);
      const activeFocus = this.deps.lifeOs.getActiveFocus(nowMs);
      if (highPri.length > 0 && !activeFocus) {
        this.lastAfternoonFocusDay = todayKey;
        this.persistMeta(META_AFTERNOON_DAY, todayKey);
        const top = highPri[0];
        const body = `High priority open: "${top.title}". Want to run a 25-minute focus block?`;
        this.setLatestInsight({
          id: `ins_afternoon_${todayKey}`,
          kind: "focus",
          title: "Afternoon Focus",
          body,
          emotion: "focused",
        });
        this.deps.onHudUpdate(this.latestInsight);
        this.deps.onPush({
          id: `pulse_focus_chk_${todayKey}`,
          source,
          title: "AFTERNOON FOCUS",
          body,
          spokenText: `Quick afternoon check-in: ${top.title} is still top priority. Say start focus for a 25-minute block.`,
          emotion: "focused",
          prop: "notetaker",
          speak: true,
        });
        pushed.push("afternoon_focus");
        return { pushed, quiet: false };
      }
    }

    // 4. Streak / Overdue Nudge (18:00–20:30, max 1x/4h)
    const FOUR_HOURS_MS = 4 * 60 * 60_000;
    if (
      mins >= 18 * 60 &&
      mins <= 20 * 60 + 30 &&
      nowMs - this.lastStreakOverdueNudgeMs >= FOUR_HOURS_MS
    ) {
      const atRisk = this.deps.lifeOs.habitsAtRisk(now, 3);
      const overdue = this.deps.lifeOs.listOverdueTasks(now);
      if (atRisk.length > 0 || overdue.length > 0) {
        this.lastStreakOverdueNudgeMs = nowMs;
        this.persistMeta(META_STREAK_OVERDUE_MS, String(nowMs));
        if (atRisk.length > 0) {
          const h = atRisk[0];
          const body = `Don't break your ${h.streak}-day "${h.name}" streak — check in before midnight.`;
          this.setLatestInsight({
            id: `ins_streak_${h.id}_${todayKey}`,
            kind: "streak",
            title: "Protect Streak",
            body,
            emotion: "curious",
          });
          this.deps.onHudUpdate(this.latestInsight);
          this.deps.onPush({
            id: `pulse_streak_${todayKey}_${h.id}`,
            source,
            title: "STREAK NUDGE",
            body,
            spokenText: `Heads up: your ${h.streak}-day ${h.name} streak is still open today.`,
            emotion: "curious",
            prop: "none",
            speak: true,
          });
          pushed.push("streak_nudge");
        } else {
          const t = overdue[0];
          const body = `Overdue task: "${t.title}". Want to knock it out or reschedule?`;
          this.setLatestInsight({
            id: `ins_overdue_${t.id}_${todayKey}`,
            kind: "overdue",
            title: "Overdue Task",
            body,
            emotion: "warning",
          });
          this.deps.onHudUpdate(this.latestInsight);
          this.deps.onPush({
            id: `pulse_overdue_${todayKey}_${t.id}`,
            source,
            title: "OVERDUE TASK",
            body,
            spokenText: `Reminder: ${t.title} is overdue. Let me know if you finished it or want to move it.`,
            emotion: "warning",
            prop: "notetaker",
            speak: true,
          });
          pushed.push("overdue_nudge");
        }
        return { pushed, quiet: false };
      }
    }

    // 5. Evening Reflection + Digest (21:00+, 1x/day)
    if (mins >= 21 * 60 && this.lastEveningReflectionDay !== todayKey) {
      this.lastEveningReflectionDay = todayKey;
      this.persistMeta(META_EVENING_DAY, todayKey);
      if (this.deps.generateDailyDigest) {
        try {
          await this.deps.generateDailyDigest(todayKey);
        } catch {
          // non-fatal
        }
      }
      if (isAborted()) {
        return { pushed, quiet: false };
      }
      const doneTasks = this.deps.lifeOs.listCompletedToday(now);
      const habits = this.deps.lifeOs.listHabits(now);
      const habitsDone = habits.filter((h) => h.done_today).length;
      const openCount = this.deps.lifeOs.listTasks({ status: "open", limit: 50 }).length;

      const summaryParts: string[] = [];
      summaryParts.push(`${doneTasks.length} ${doneTasks.length === 1 ? "task" : "tasks"} completed`);
      if (habits.length > 0) {
        summaryParts.push(`${habitsDone}/${habits.length} habits checked in`);
      }
      if (openCount > 0) {
        summaryParts.push(`${openCount} carrying to tomorrow`);
      }
      const body = `Evening wrap-up: ${summaryParts.join(" · ")}.`;
      this.setLatestInsight({
        id: `ins_evening_${todayKey}`,
        kind: "brief",
        title: "Evening Wrap-up",
        body,
        emotion: "happy",
      });
      this.deps.onHudUpdate(this.latestInsight);
      this.deps.onPush({
        id: `pulse_evening_${todayKey}`,
        source,
        title: "EVENING REFLECTION",
        body,
        spokenText: `Good evening. Today you wrapped up ${doneTasks.length} ${doneTasks.length === 1 ? "task" : "tasks"}${habits.length > 0 ? ` and ${habitsDone} of ${habits.length} habits` : ""}. Your daily digest is ready.`,
        emotion: "happy",
        prop: "notetaker",
        speak: true,
      });
      pushed.push("evening_reflection");
      return { pushed, quiet: false };
    }

    // Regular quiet/silent HUD refresh
    this.deps.onHudUpdate(this.latestInsight);
    return { pushed, quiet: false };
  }
}
