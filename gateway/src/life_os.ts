import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import type {
  AgentJob,
  EdisonEmotion,
  GatewayToDeviceMsg,
  HudFocusSession,
  HudHabit,
  HudInsight,
  HudTask,
  HudTimer,
} from "../../shared/protocol.js";
import type { VaultStore } from "./vault.js";

export type TaskPriority = 1 | 2 | 3;
export type TaskStatus = "open" | "done" | "archived";
export type HabitCadence = "daily" | "weekday";
export type GoalDomain = "work" | "health" | "personal" | "learning";
export type GoalStatus = "active" | "done";
export type FocusStatus = "active" | "completed" | "cancelled";
export type MemoryCategory = "preference" | "person" | "fact" | "routine";

export interface LifeTask {
  id: string;
  title: string;
  priority: TaskPriority;
  status: TaskStatus;
  due_at: string | null;
  project: string | null;
  created_at: string;
  completed_at: string | null;
}

export interface LifeHabit {
  id: string;
  name: string;
  cadence: HabitCadence;
  streak: number;
  best_streak: number;
  last_done_date: string | null;
  created_at: string;
  done_today: boolean;
}

export interface LifeGoal {
  id: string;
  title: string;
  domain: GoalDomain;
  progress_pct: number;
  next_milestone: string | null;
  status: GoalStatus;
  updated_at: string;
}

export interface LifeFocusSession {
  id: string;
  label: string;
  started_at_ms: number;
  ends_at_ms: number;
  duration_sec: number;
  status: FocusStatus;
}

export interface LifeTimer {
  id: string;
  label: string;
  duration_sec: number;
  fire_at_ms: number;
}

export interface LifeMemory {
  id: string;
  category: MemoryCategory;
  content: string;
  created_at: string;
}

export type HudStateMessage = Extract<GatewayToDeviceMsg, { type: "hud_state" }>;

export interface HudSnapshotDeps {
  jobs?: AgentJob[];
  insight?: HudInsight | null;
  briefingSummary?: string;
  now?: Date;
}

function clip(text: string, maxLen: number): string {
  const clean = text.replace(/\s+/g, " ").trim();
  if (clean.length <= maxLen) return clean;
  return `${clean.slice(0, Math.max(1, maxLen - 1)).trimEnd()}…`;
}

export function normalizePriority(raw?: string | number): TaskPriority {
  if (raw === 1 || raw === "1") return 1;
  if (raw === 3 || raw === "3") return 3;
  if (typeof raw === "string") {
    const s = raw.trim().toLowerCase();
    if (s === "high" || s === "urgent" || s === "p1") return 1;
    if (s === "low" || s === "p3") return 3;
  }
  return 2;
}

export function formatLocalDateKey(now: Date, timeZone: string): string {
  try {
    const parts = new Intl.DateTimeFormat("en-CA", {
      timeZone,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
    }).formatToParts(now);
    const y = parts.find((p) => p.type === "year")?.value;
    const m = parts.find((p) => p.type === "month")?.value;
    const d = parts.find((p) => p.type === "day")?.value;
    if (y && m && d) return `${y}-${m}-${d}`;
  } catch {
    // fallback to UTC
  }
  return now.toISOString().slice(0, 10);
}

export function getLocalHourMinute(now: Date, timeZone: string): { hour: number; minute: number } {
  try {
    const parts = new Intl.DateTimeFormat("en-US", {
      timeZone,
      hour: "numeric",
      minute: "numeric",
      hour12: false,
    }).formatToParts(now);
    const h = Number.parseInt(parts.find((p) => p.type === "hour")?.value ?? "", 10);
    const m = Number.parseInt(parts.find((p) => p.type === "minute")?.value ?? "", 10);
    if (Number.isFinite(h) && Number.isFinite(m)) {
      return { hour: h % 24, minute: m };
    }
  } catch {
    // fallback to UTC
  }
  return { hour: now.getUTCHours(), minute: now.getUTCMinutes() };
}

function addDaysToDateKey(dateKey: string, deltaDays: number): string {
  const [y, m, d] = dateKey.split("-").map((n) => Number.parseInt(n, 10));
  const dt = new Date(Date.UTC(y, m - 1, d + deltaDays));
  return dt.toISOString().slice(0, 10);
}

function dayOfWeekForDateKey(dateKey: string): number {
  const [y, m, d] = dateKey.split("-").map((n) => Number.parseInt(n, 10));
  return new Date(Date.UTC(y, m - 1, d)).getUTCDay(); // 0=Sun, 1=Mon, ..., 6=Sat
}

function isStreakAlive(lastDoneDate: string | null, todayKey: string, cadence: HabitCadence): boolean {
  if (!lastDoneDate) return false;
  if (lastDoneDate >= todayKey) return true;
  const yesterday = addDaysToDateKey(todayKey, -1);
  if (lastDoneDate === yesterday) return true;
  if (cadence === "weekday") {
    const dow = dayOfWeekForDateKey(todayKey);
    // On Monday (1), Friday (-3) or Saturday (-2) or Sunday (-1) keeps a weekday streak alive.
    if (dow === 1) {
      return (
        lastDoneDate === addDaysToDateKey(todayKey, -3) ||
        lastDoneDate === addDaysToDateKey(todayKey, -2)
      );
    }
    // On Sunday (0), Friday (-2) keeps it alive.
    if (dow === 0) {
      return lastDoneDate === addDaysToDateKey(todayKey, -2);
    }
  }
  return false;
}

function daysBetweenDateKeys(fromKey: string, toKey: string): number {
  const [fy, fm, fd] = fromKey.split("-").map((n) => Number.parseInt(n, 10));
  const [ty, tm, td] = toKey.split("-").map((n) => Number.parseInt(n, 10));
  const fromUtc = Date.UTC(fy, fm - 1, fd);
  const toUtc = Date.UTC(ty, tm - 1, td);
  return Math.round((toUtc - fromUtc) / 86_400_000);
}

interface ParsedDueInfo {
  dueKey: string;
  hasExplicitTime: boolean;
  /** Exact epoch ms when due_at carries a timezone/UTC offset, else null for local-wall-clock comparison. */
  epochMs: number | null;
  localMinutes: number | null;
  displayDateForTime: Date | null;
}

function parseDueAt(rawDueAt: string | null, timeZone: string): ParsedDueInfo | null {
  if (!rawDueAt) return null;
  const trimmed = rawDueAt.trim();
  if (!trimmed) return null;

  // 1. Date-only ISO ("YYYY-MM-DD"): treat as calendar date in the user's local timezone
  //    (Date.parse("YYYY-MM-DD") uses UTC midnight, which shifts to yesterday in Americas!).
  if (/^\d{4}-\d{2}-\d{2}$/.test(trimmed)) {
    return {
      dueKey: trimmed,
      hasExplicitTime: false,
      epochMs: null,
      localMinutes: null,
      displayDateForTime: null,
    };
  }

  // 2. Naive local ISO datetime without Z or numeric offset ("YYYY-MM-DDTHH:mm[:ss]")
  const naiveMatch = trimmed.match(/^(\d{4}-\d{2}-\d{2})[T ](\d{1,2}):(\d{2})(?::\d{2}(?:\.\d+)?)?$/);
  if (naiveMatch) {
    const h = Number.parseInt(naiveMatch[2], 10);
    const m = Number.parseInt(naiveMatch[3], 10);
    if (h >= 0 && h < 24 && m >= 0 && m < 60) {
      return {
        dueKey: naiveMatch[1],
        hasExplicitTime: true,
        epochMs: null,
        localMinutes: h * 60 + m,
        displayDateForTime: null,
      };
    }
  }

  // 3. Full timestamp with timezone / offset (or RFC string)
  const parsed = Date.parse(trimmed);
  if (!Number.isFinite(parsed)) return null;
  const dueDate = new Date(parsed);
  const dueKey = formatLocalDateKey(dueDate, timeZone);
  const hasExplicitTime = trimmed.includes("T") || /\d:\d/.test(trimmed);
  return {
    dueKey,
    hasExplicitTime,
    epochMs: parsed,
    localMinutes: null,
    displayDateForTime: dueDate,
  };
}

function isDueAtOverdue(dueAt: string | null, now: Date, todayKey: string, timeZone: string): boolean {
  const info = parseDueAt(dueAt, timeZone);
  if (!info) return false;
  if (info.dueKey < todayKey) return true;
  if (info.dueKey > todayKey || !info.hasExplicitTime) return false;
  if (info.epochMs !== null) {
    return info.epochMs < now.getTime();
  }
  if (info.localMinutes !== null) {
    const { hour, minute } = getLocalHourMinute(now, timeZone);
    return info.localMinutes < hour * 60 + minute;
  }
  return false;
}

function formatLocalClockMinutes(totalMins: number): string {
  const h24 = Math.floor(totalMins / 60) % 24;
  const m = totalMins % 60;
  const suffix = h24 >= 12 ? "pm" : "am";
  const h12 = h24 % 12 === 0 ? 12 : h24 % 12;
  return m === 0 ? `${h12}${suffix}` : `${h12}:${String(m).padStart(2, "0")}${suffix}`;
}

function formatShortMonthDay(dateKey: string): string {
  const [y, m, d] = dateKey.split("-").map((n) => Number.parseInt(n, 10));
  if (!Number.isFinite(y) || !Number.isFinite(m) || !Number.isFinite(d)) return dateKey.slice(5);
  try {
    return new Intl.DateTimeFormat("en-US", {
      timeZone: "UTC",
      month: "short",
      day: "numeric",
    }).format(new Date(Date.UTC(y, m - 1, d)));
  } catch {
    return dateKey.slice(5);
  }
}

export function formatDueLabel(
  dueAt: string | null,
  todayKey: string,
  timeZone: string,
  now?: Date
): string | undefined {
  if (!dueAt) return undefined;
  const trimmed = dueAt.trim();
  if (!trimmed) return undefined;
  const info = parseDueAt(trimmed, timeZone);
  if (!info) {
    return clip(trimmed, 16);
  }
  if (info.dueKey < todayKey) {
    const daysLate = daysBetweenDateKeys(info.dueKey, todayKey);
    return daysLate >= 2 ? `Overdue ${daysLate}d` : "Overdue";
  }
  if (info.dueKey === todayKey) {
    if (now && isDueAtOverdue(trimmed, now, todayKey, timeZone)) {
      return "Overdue";
    }
    if (info.hasExplicitTime) {
      if (info.localMinutes !== null) {
        return formatLocalClockMinutes(info.localMinutes);
      }
      if (info.displayDateForTime) {
        try {
          return new Intl.DateTimeFormat("en-US", {
            timeZone,
            hour: "numeric",
            minute: "2-digit",
          })
            .format(info.displayDateForTime)
            .replace(":00 ", "")
            .replace(" ", "")
            .toLowerCase();
        } catch {
          return "Today";
        }
      }
    }
    return "Today";
  }
  const tomorrowKey = addDaysToDateKey(todayKey, 1);
  if (info.dueKey === tomorrowKey) return "Tomorrow";
  return formatShortMonthDay(info.dueKey);
}

function escapeRegExp(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function fuzzyTitleMatches(candidateTitle: string, rawQuery: string): boolean {
  const tLow = candidateTitle.trim().toLowerCase();
  const qLow = rawQuery.trim().toLowerCase();
  if (!tLow || !qLow) return false;
  if (tLow === qLow) return true;
  if (qLow.length >= 3 && tLow.includes(qLow)) return true;
  if (tLow.length >= 4 && qLow.length <= tLow.length + 18) {
    const wordRe = new RegExp(`(?:^|\\b)${escapeRegExp(tLow)}(?:\\b|$)`, "i");
    if (wordRe.test(qLow)) return true;
  }
  return false;
}

function writeFileAtomic(targetPath: string, content: string): void {
  const dir = path.dirname(targetPath);
  const tmpPath = path.join(
    dir,
    `.${path.basename(targetPath)}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`
  );
  try {
    fs.writeFileSync(tmpPath, content, "utf8");
    fs.renameSync(tmpPath, targetPath);
  } catch (err) {
    try {
      if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
    } catch {}
    throw err;
  }
}

export class LifeOsStore {
  private readonly vault: VaultStore;
  readonly timeZone: string;
  private readonly lifeDir: string;

  constructor(vault: VaultStore, timeZone = "America/Chicago") {
    this.vault = vault;
    this.timeZone = timeZone;
    this.lifeDir = path.join(vault.rootDir, "life");
    fs.mkdirSync(this.lifeDir, { recursive: true });
    this.initSchema();
  }

  private initSchema(): void {
    this.vault.db.exec(`
      CREATE TABLE IF NOT EXISTS life_tasks (
        id TEXT PRIMARY KEY,
        title TEXT NOT NULL,
        priority INTEGER NOT NULL DEFAULT 2,
        status TEXT NOT NULL DEFAULT 'open',
        due_at TEXT,
        project TEXT,
        created_at TEXT NOT NULL,
        completed_at TEXT
      );
      CREATE TABLE IF NOT EXISTS life_habits (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        cadence TEXT NOT NULL DEFAULT 'daily',
        streak INTEGER NOT NULL DEFAULT 0,
        best_streak INTEGER NOT NULL DEFAULT 0,
        last_done_date TEXT,
        created_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS life_goals (
        id TEXT PRIMARY KEY,
        title TEXT NOT NULL,
        domain TEXT NOT NULL DEFAULT 'personal',
        progress_pct INTEGER NOT NULL DEFAULT 0,
        next_milestone TEXT,
        status TEXT NOT NULL DEFAULT 'active',
        updated_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS life_focus (
        id TEXT PRIMARY KEY,
        label TEXT NOT NULL,
        started_at_ms INTEGER NOT NULL,
        ends_at_ms INTEGER NOT NULL,
        duration_sec INTEGER NOT NULL,
        status TEXT NOT NULL DEFAULT 'active'
      );
      CREATE TABLE IF NOT EXISTS life_timers (
        id TEXT PRIMARY KEY,
        label TEXT NOT NULL,
        duration_sec INTEGER NOT NULL,
        fire_at_ms INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS life_memories (
        id TEXT PRIMARY KEY,
        category TEXT NOT NULL DEFAULT 'fact',
        content TEXT NOT NULL,
        created_at TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS life_meta (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_life_tasks_status_pri ON life_tasks(status, priority, due_at);
      CREATE INDEX IF NOT EXISTS idx_life_focus_status ON life_focus(status, ends_at_ms);
    `);
  }

  getMeta(key: string): string | null {
    const row = this.vault.db
      .prepare(`SELECT value FROM life_meta WHERE key = ?`)
      .get(key) as { value?: unknown } | undefined;
    return row && typeof row.value === "string" ? row.value : null;
  }

  setMeta(key: string, value: string): void {
    this.vault.db
      .prepare(`INSERT OR REPLACE INTO life_meta (key, value) VALUES (?, ?)`)
      .run(key, value);
  }

  localDateKey(now = new Date()): string {
    return formatLocalDateKey(now, this.timeZone);
  }

  // ---- Tasks ---------------------------------------------------------------

  addTask(opts: {
    title: string;
    priority?: TaskPriority | string;
    due_at?: string | null;
    project?: string | null;
    now?: Date;
  }): LifeTask {
    const title = opts.title.replace(/\s+/g, " ").trim().slice(0, 240);
    if (!title) throw new Error("Task title is required");
    const priority = normalizePriority(opts.priority);
    const due_at = opts.due_at?.trim() || null;
    const project = opts.project?.trim().slice(0, 48) || null;

    // Idempotent deduplication against identical open tasks
    const existingRow = this.vault.db
      .prepare(
        `SELECT id, title, priority, status, due_at, project, created_at, completed_at
         FROM life_tasks
         WHERE status = 'open' AND lower(title) = lower(?)
         LIMIT 1`
      )
      .get(title) as Record<string, unknown> | undefined;
    if (existingRow) {
      const existing = this.rowToTask(existingRow);
      const nextPriority: TaskPriority =
        opts.priority !== undefined ? (Math.min(existing.priority, priority) as TaskPriority) : existing.priority;
      const nextDue = due_at ?? existing.due_at;
      const nextProject = project ?? existing.project;
      if (
        nextPriority !== existing.priority ||
        nextDue !== existing.due_at ||
        nextProject !== existing.project
      ) {
        this.vault.db
          .prepare(`UPDATE life_tasks SET priority = ?, due_at = ?, project = ? WHERE id = ?`)
          .run(nextPriority, nextDue, nextProject, existing.id);
        this.mirrorTasksMarkdown();
      }
      return {
        ...existing,
        priority: nextPriority,
        due_at: nextDue,
        project: nextProject,
      };
    }

    const id = `tsk_${crypto.randomBytes(4).toString("hex")}`;
    const created_at = (opts.now ?? new Date()).toISOString();

    this.vault.db
      .prepare(
        `INSERT INTO life_tasks (id, title, priority, status, due_at, project, created_at, completed_at)
         VALUES (?, ?, ?, 'open', ?, ?, ?, NULL)`
      )
      .run(id, title, priority, due_at, project, created_at);

    this.mirrorTasksMarkdown();
    return {
      id,
      title,
      priority,
      status: "open",
      due_at,
      project,
      created_at,
      completed_at: null,
    };
  }

  getTask(id: string): LifeTask | null {
    const row = this.vault.db
      .prepare(
        `SELECT id, title, priority, status, due_at, project, created_at, completed_at
         FROM life_tasks WHERE id = ?`
      )
      .get(id) as Record<string, unknown> | undefined;
    return row ? this.rowToTask(row) : null;
  }

  findTask(idOrTitle: string, includeDone = false): LifeTask | null {
    const clean = idOrTitle.trim();
    if (!clean) return null;
    const byId = this.getTask(clean);
    if (byId && (includeDone || byId.status === "open")) return byId;

    const tasks = this.listTasks({ status: includeDone ? "all" : "open", limit: 100 });
    const low = clean.toLowerCase();
    const exact = tasks.find((t) => t.title.toLowerCase() === low);
    if (exact) return exact;
    const fuzzy = tasks.find((t) => fuzzyTitleMatches(t.title, clean));
    return fuzzy ?? null;
  }

  listTasks(opts?: { status?: TaskStatus | "all"; limit?: number }): LifeTask[] {
    const limit = Math.max(1, Math.min(200, opts?.limit ?? 50));
    const status = opts?.status ?? "open";
    const rows =
      status === "all"
        ? (this.vault.db
            .prepare(
              `SELECT id, title, priority, status, due_at, project, created_at, completed_at
               FROM life_tasks
               ORDER BY CASE status WHEN 'open' THEN 0 WHEN 'done' THEN 1 ELSE 2 END,
                        priority ASC,
                        CASE WHEN due_at IS NULL THEN 1 ELSE 0 END,
                        due_at ASC,
                        created_at DESC
               LIMIT ?`
            )
            .all(limit) as Array<Record<string, unknown>>)
        : (this.vault.db
            .prepare(
              `SELECT id, title, priority, status, due_at, project, created_at, completed_at
               FROM life_tasks
               WHERE status = ?
               ORDER BY priority ASC,
                        CASE WHEN due_at IS NULL THEN 1 ELSE 0 END,
                        due_at ASC,
                        created_at DESC
               LIMIT ?`
            )
            .all(status, limit) as Array<Record<string, unknown>>);
    return rows.map((r) => this.rowToTask(r));
  }

  completeTask(idOrTitle: string, now = new Date()): LifeTask | null {
    const task = this.findTask(idOrTitle, false);
    if (!task) return null;
    const completedAt = now.toISOString();
    this.vault.db
      .prepare(`UPDATE life_tasks SET status = 'done', completed_at = ? WHERE id = ?`)
      .run(completedAt, task.id);
    this.mirrorTasksMarkdown();
    return { ...task, status: "done", completed_at: completedAt };
  }

  toggleTask(id: string, now = new Date()): LifeTask | null {
    const task = this.getTask(id);
    if (!task) return null;
    const nextStatus: TaskStatus = task.status === "done" ? "open" : "done";
    const completedAt = nextStatus === "done" ? now.toISOString() : null;
    this.vault.db
      .prepare(`UPDATE life_tasks SET status = ?, completed_at = ? WHERE id = ?`)
      .run(nextStatus, completedAt, task.id);
    this.mirrorTasksMarkdown();
    return { ...task, status: nextStatus, completed_at: completedAt };
  }

  reprioritizeTask(idOrTitle: string, priority: TaskPriority | string): LifeTask | null {
    const task = this.findTask(idOrTitle, true);
    if (!task) return null;
    const p = normalizePriority(priority);
    this.vault.db.prepare(`UPDATE life_tasks SET priority = ? WHERE id = ?`).run(p, task.id);
    this.mirrorTasksMarkdown();
    return { ...task, priority: p };
  }

  deleteTask(idOrTitle: string): boolean {
    const task = this.findTask(idOrTitle, true);
    if (!task) return false;
    this.vault.db.prepare(`DELETE FROM life_tasks WHERE id = ?`).run(task.id);
    this.mirrorTasksMarkdown();
    return true;
  }

  listCompletedToday(now = new Date()): LifeTask[] {
    const todayKey = this.localDateKey(now);
    const done = this.listTasks({ status: "done", limit: 100 });
    return done.filter((t) => {
      if (!t.completed_at) return false;
      const ms = Date.parse(t.completed_at);
      return Number.isFinite(ms) && this.localDateKey(new Date(ms)) === todayKey;
    });
  }

  listOverdueTasks(now = new Date()): LifeTask[] {
    const todayKey = this.localDateKey(now);
    return this.listTasks({ status: "open", limit: 100 }).filter((t) =>
      isDueAtOverdue(t.due_at, now, todayKey, this.timeZone)
    );
  }

  // ---- Habits --------------------------------------------------------------

  addHabit(opts: { name: string; cadence?: HabitCadence; now?: Date }): LifeHabit {
    const name = opts.name.replace(/\s+/g, " ").trim().slice(0, 120);
    if (!name) throw new Error("Habit name is required");
    const now = opts.now ?? new Date();
    // Deduplicate strictly on exact case-insensitive name so "Crunch" never collides with "Run"!
    const exactExisting = this.listHabits(now).find((h) => h.name.toLowerCase() === name.toLowerCase());
    if (exactExisting) return exactExisting;

    const id = `hab_${crypto.randomBytes(4).toString("hex")}`;
    const cadence: HabitCadence = opts.cadence === "weekday" ? "weekday" : "daily";
    const created_at = now.toISOString();

    this.vault.db
      .prepare(
        `INSERT INTO life_habits (id, name, cadence, streak, best_streak, last_done_date, created_at)
         VALUES (?, ?, ?, 0, 0, NULL, ?)`
      )
      .run(id, name, cadence, created_at);

    this.mirrorHabitsMarkdown(now);
    return {
      id,
      name,
      cadence,
      streak: 0,
      best_streak: 0,
      last_done_date: null,
      created_at,
      done_today: false,
    };
  }

  listHabits(now = new Date()): LifeHabit[] {
    const todayKey = this.localDateKey(now);
    const rows = this.vault.db
      .prepare(
        `SELECT id, name, cadence, streak, best_streak, last_done_date, created_at
         FROM life_habits
         ORDER BY created_at ASC`
      )
      .all() as Array<Record<string, unknown>>;
    return rows.map((r) => this.rowToHabit(r, todayKey));
  }

  findHabit(idOrName: string, now = new Date()): LifeHabit | null {
    const clean = idOrName.trim();
    if (!clean) return null;
    const habits = this.listHabits(now);
    const byId = habits.find((h) => h.id === clean);
    if (byId) return byId;
    const low = clean.toLowerCase();
    const exact = habits.find((h) => h.name.toLowerCase() === low);
    if (exact) return exact;
    return habits.find((h) => fuzzyTitleMatches(h.name, clean)) ?? null;
  }

  checkinHabit(idOrName: string, now = new Date()): { habit: LifeHabit; alreadyDone: boolean } | null {
    const habit = this.findHabit(idOrName, now);
    if (!habit) return null;
    const todayKey = this.localDateKey(now);
    if (habit.last_done_date && habit.last_done_date >= todayKey) {
      return { habit: { ...habit, done_today: true }, alreadyDone: true };
    }

    const alive = isStreakAlive(habit.last_done_date, todayKey, habit.cadence);
    const nextStreak = alive ? habit.streak + 1 : 1;
    const nextBest = Math.max(habit.best_streak, nextStreak);

    this.vault.db
      .prepare(`UPDATE life_habits SET streak = ?, best_streak = ?, last_done_date = ? WHERE id = ?`)
      .run(nextStreak, nextBest, todayKey, habit.id);

    this.mirrorHabitsMarkdown(now);
    return {
      habit: {
        ...habit,
        streak: nextStreak,
        best_streak: nextBest,
        last_done_date: todayKey,
        done_today: true,
      },
      alreadyDone: false,
    };
  }

  habitsAtRisk(now = new Date(), minStreak = 3): LifeHabit[] {
    const todayKey = this.localDateKey(now);
    const dow = dayOfWeekForDateKey(todayKey);
    const isWeekend = dow === 0 || dow === 6;
    return this.listHabits(now).filter((h) => {
      if (h.done_today || h.streak < minStreak) return false;
      if (h.cadence === "weekday" && isWeekend) return false;
      return true;
    });
  }

  // ---- Goals ---------------------------------------------------------------

  addGoal(opts: {
    title: string;
    domain?: GoalDomain | string;
    progress_pct?: number;
    next_milestone?: string | null;
    now?: Date;
  }): LifeGoal {
    const title = opts.title.replace(/\s+/g, " ").trim().slice(0, 180);
    if (!title) throw new Error("Goal title is required");
    const rawPct = Number(opts.progress_pct ?? 0);
    const progress_pct = Number.isFinite(rawPct) ? Math.max(0, Math.min(100, Math.round(rawPct))) : 0;

    const existingActive = this.listGoals("active").find(
      (g) => g.title.toLowerCase() === title.toLowerCase()
    );
    if (existingActive) {
      return (
        this.updateGoal(
          existingActive.id,
          {
            domain: opts.domain,
            progress_pct: opts.progress_pct !== undefined ? progress_pct : undefined,
            next_milestone: opts.next_milestone,
          },
          opts.now
        ) ?? existingActive
      );
    }

    const id = `gol_${crypto.randomBytes(4).toString("hex")}`;
    const domain = this.normalizeDomain(opts.domain);
    const next_milestone = opts.next_milestone?.trim() || null;
    const status: GoalStatus = progress_pct >= 100 ? "done" : "active";
    const updated_at = (opts.now ?? new Date()).toISOString();

    this.vault.db
      .prepare(
        `INSERT INTO life_goals (id, title, domain, progress_pct, next_milestone, status, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`
      )
      .run(id, title, domain, progress_pct, next_milestone, status, updated_at);

    this.mirrorGoalsMarkdown();
    return { id, title, domain, progress_pct, next_milestone, status, updated_at };
  }

  listGoals(status: GoalStatus | "all" = "active"): LifeGoal[] {
    const rows =
      status === "all"
        ? (this.vault.db
            .prepare(
              `SELECT id, title, domain, progress_pct, next_milestone, status, updated_at
               FROM life_goals ORDER BY updated_at DESC`
            )
            .all() as Array<Record<string, unknown>>)
        : (this.vault.db
            .prepare(
              `SELECT id, title, domain, progress_pct, next_milestone, status, updated_at
               FROM life_goals WHERE status = ? ORDER BY updated_at DESC`
            )
            .all(status) as Array<Record<string, unknown>>);
    return rows.map((r) => this.rowToGoal(r));
  }

  updateGoal(
    idOrTitle: string,
    patch: {
      progress_pct?: number;
      next_milestone?: string | null;
      status?: GoalStatus;
      domain?: GoalDomain | string;
    },
    now = new Date()
  ): LifeGoal | null {
    const clean = idOrTitle.trim();
    if (!clean) return null;
    const all = this.listGoals("all");
    const low = clean.toLowerCase();
    const goal =
      all.find((g) => g.id === clean) ??
      all.find((g) => g.title.toLowerCase() === low) ??
      all.find((g) => fuzzyTitleMatches(g.title, clean));
    if (!goal) return null;

    const rawPatchPct = patch.progress_pct !== undefined ? Number(patch.progress_pct) : NaN;
    const progress_pct =
      patch.progress_pct !== undefined && Number.isFinite(rawPatchPct)
        ? Math.max(0, Math.min(100, Math.round(rawPatchPct)))
        : goal.progress_pct;
    const next_milestone =
      patch.next_milestone !== undefined ? patch.next_milestone?.trim() || null : goal.next_milestone;
    const domain = patch.domain !== undefined ? this.normalizeDomain(patch.domain) : goal.domain;
    const status: GoalStatus = patch.status ?? (progress_pct >= 100 ? "done" : goal.status);
    const updated_at = now.toISOString();

    this.vault.db
      .prepare(
        `UPDATE life_goals SET domain = ?, progress_pct = ?, next_milestone = ?, status = ?, updated_at = ?
         WHERE id = ?`
      )
      .run(domain, progress_pct, next_milestone, status, updated_at, goal.id);

    this.mirrorGoalsMarkdown();
    return { ...goal, domain, progress_pct, next_milestone, status, updated_at };
  }

  // ---- Focus Sessions ------------------------------------------------------

  startFocus(label: string, durationSec: number, nowMs = Date.now()): LifeFocusSession {
    const cleanLabel = (label.replace(/\s+/g, " ").trim() || "Deep Focus").slice(0, 80);
    const rawSec = Number(durationSec);
    const secs = Math.max(60, Math.min(4 * 3600, Math.round(Number.isFinite(rawSec) ? rawSec : 1500)));
    // Settle any prior active rows accurately: already-finished ones complete; still-running ones cancel.
    this.vault.db
      .prepare(
        `UPDATE life_focus
         SET status = CASE WHEN ends_at_ms <= ? THEN 'completed' ELSE 'cancelled' END
         WHERE status = 'active'`
      )
      .run(nowMs);

    const id = `foc_${crypto.randomBytes(4).toString("hex")}`;
    const endsAtMs = nowMs + secs * 1000;
    this.vault.db
      .prepare(
        `INSERT INTO life_focus (id, label, started_at_ms, ends_at_ms, duration_sec, status)
         VALUES (?, ?, ?, ?, ?, 'active')`
      )
      .run(id, cleanLabel, nowMs, endsAtMs, secs);

    return {
      id,
      label: cleanLabel,
      started_at_ms: nowMs,
      ends_at_ms: endsAtMs,
      duration_sec: secs,
      status: "active",
    };
  }

  stopFocus(finalStatus: "cancelled" | "completed" = "cancelled", nowMs?: number): LifeFocusSession | null {
    if (nowMs !== undefined) {
      this.expireFocusSessions(nowMs);
    }
    const row = this.vault.db
      .prepare(
        `SELECT id, label, started_at_ms, ends_at_ms, duration_sec, status
         FROM life_focus WHERE status = 'active' ORDER BY started_at_ms DESC LIMIT 1`
      )
      .get() as Record<string, unknown> | undefined;
    if (!row) return null;
    const session = this.rowToFocus(row);
    this.vault.db.prepare(`UPDATE life_focus SET status = ? WHERE id = ?`).run(finalStatus, session.id);
    return { ...session, status: finalStatus };
  }

  getActiveFocus(nowMs = Date.now()): LifeFocusSession | null {
    const row = this.vault.db
      .prepare(
        `SELECT id, label, started_at_ms, ends_at_ms, duration_sec, status
         FROM life_focus WHERE status = 'active' AND ends_at_ms > ? ORDER BY started_at_ms DESC LIMIT 1`
      )
      .get(nowMs) as Record<string, unknown> | undefined;
    return row ? this.rowToFocus(row) : null;
  }

  expireFocusSessions(nowMs = Date.now()): LifeFocusSession[] {
    const rows = this.vault.db
      .prepare(
        `SELECT id, label, started_at_ms, ends_at_ms, duration_sec, status
         FROM life_focus WHERE status = 'active' AND ends_at_ms <= ?`
      )
      .all(nowMs) as Array<Record<string, unknown>>;
    if (rows.length === 0) return [];
    this.vault.db
      .prepare(`UPDATE life_focus SET status = 'completed' WHERE status = 'active' AND ends_at_ms <= ?`)
      .run(nowMs);
    return rows.map((r) => ({ ...this.rowToFocus(r), status: "completed" }));
  }

  // ---- Timers --------------------------------------------------------------

  trackTimer(timer: LifeTimer): LifeTimer {
    this.vault.db
      .prepare(
        `INSERT OR REPLACE INTO life_timers (id, label, duration_sec, fire_at_ms)
         VALUES (?, ?, ?, ?)`
      )
      .run(timer.id, timer.label, timer.duration_sec, timer.fire_at_ms);
    return timer;
  }

  cancelTimer(id?: string): boolean {
    if (id) {
      const res = this.vault.db.prepare(`DELETE FROM life_timers WHERE id = ?`).run(id);
      return Number(res.changes ?? 0) > 0;
    }
    const res = this.vault.db.prepare(`DELETE FROM life_timers`).run();
    return Number(res.changes ?? 0) > 0;
  }

  cancelFocusTimers(nowMs?: number): string[] {
    const active =
      nowMs !== undefined
        ? this.listActiveTimers(nowMs)
        : (this.vault.db
            .prepare(`SELECT id, label FROM life_timers ORDER BY fire_at_ms ASC`)
            .all() as Array<Record<string, unknown>>).map((r) => ({
            id: String(r.id),
            label: String(r.label),
          }));
    const focusIds = active.filter((t) => /^focus:/i.test(t.label.trim())).map((t) => t.id);
    for (const id of focusIds) {
      this.cancelTimer(id);
    }
    return focusIds;
  }

  listActiveTimers(nowMs = Date.now()): LifeTimer[] {
    this.vault.db.prepare(`DELETE FROM life_timers WHERE fire_at_ms <= ?`).run(nowMs);
    const rows = this.vault.db
      .prepare(`SELECT id, label, duration_sec, fire_at_ms FROM life_timers ORDER BY fire_at_ms ASC`)
      .all() as Array<Record<string, unknown>>;
    return rows.map((r) => ({
      id: String(r.id),
      label: String(r.label),
      duration_sec: Number(r.duration_sec),
      fire_at_ms: Number(r.fire_at_ms),
    }));
  }

  // ---- Personal Memories ---------------------------------------------------

  remember(opts: { category?: MemoryCategory | string; content: string; now?: Date }): {
    memory: LifeMemory;
    added: boolean;
  } {
    const content = opts.content.replace(/^[-*•]\s*/, "").replace(/\s+/g, " ").trim().slice(0, 500);
    if (!content) throw new Error("Memory content is required");
    const category = this.normalizeMemoryCategory(opts.category);

    const existing = this.vault.db
      .prepare(`SELECT id, category, content, created_at FROM life_memories WHERE lower(content) = lower(?) LIMIT 1`)
      .get(content) as Record<string, unknown> | undefined;
    if (existing) {
      return { memory: this.rowToMemory(existing), added: false };
    }

    const id = `mem_${crypto.randomBytes(4).toString("hex")}`;
    const created_at = (opts.now ?? new Date()).toISOString();
    this.vault.db
      .prepare(`INSERT INTO life_memories (id, category, content, created_at) VALUES (?, ?, ?, ?)`)
      .run(id, category, content, created_at);

    // Mirror to vault/memory/profile.md for 100% backward compatibility
    this.vault.appendProfileFact(content);

    return {
      memory: { id, category, content, created_at },
      added: true,
    };
  }

  listMemories(limit = 30): LifeMemory[] {
    const rows = this.vault.db
      .prepare(`SELECT id, category, content, created_at FROM life_memories ORDER BY created_at DESC LIMIT ?`)
      .all(Math.max(1, Math.min(200, limit))) as Array<Record<string, unknown>>;
    return rows.map((r) => this.rowToMemory(r));
  }

  forgetMemory(idOrText: string): boolean {
    const clean = idOrText.trim();
    if (!clean) return false;
    const byId = this.vault.db.prepare(`DELETE FROM life_memories WHERE id = ?`).run(clean);
    if (Number(byId.changes ?? 0) > 0) return true;
    const low = clean.toLowerCase();
    const all = this.listMemories(200);
    const match = all.find((m) => m.content.toLowerCase().includes(low));
    if (!match) return false;
    const res = this.vault.db.prepare(`DELETE FROM life_memories WHERE id = ?`).run(match.id);
    return Number(res.changes ?? 0) > 0;
  }

  memoryCount(): number {
    const row = this.vault.db.prepare(`SELECT COUNT(*) AS c FROM life_memories`).get() as { c: number } | undefined;
    return Number(row?.c ?? 0);
  }

  // ---- Prompt Context & HUD Snapshot ---------------------------------------

  getPromptContext(maxChars = 900, now = new Date()): string {
    const nowMs = now.getTime();
    const openTasks = this.listTasks({ status: "open", limit: 5 });
    const habits = this.listHabits(now);
    const openHabits = habits.filter((h) => !h.done_today);
    const activeFocus = this.getActiveFocus(nowMs);
    const timers = this.listActiveTimers(nowMs);
    const goals = this.listGoals("active").slice(0, 3);

    const lines: string[] = [];
    if (activeFocus) {
      const remMin = Math.max(1, Math.ceil((activeFocus.ends_at_ms - nowMs) / 60_000));
      lines.push(`Active focus: "${activeFocus.label}" (${remMin}m left)`);
    }
    if (timers.length > 0) {
      const tList = timers
        .slice(0, 3)
        .map((t) => {
          const remSec = Math.max(1, Math.ceil((t.fire_at_ms - nowMs) / 1000));
          return remSec >= 60 ? `${t.label} (${Math.ceil(remSec / 60)}m)` : `${t.label} (${remSec}s)`;
        })
        .join(", ");
      lines.push(`Active timers: ${tList}`);
    }
    if (openTasks.length > 0) {
      const top = openTasks
        .slice(0, 3)
        .map((t) => `[P${t.priority}] ${t.title}${t.due_at ? ` (due ${t.due_at})` : ""}`)
        .join("; ");
      lines.push(`Top priorities (${openTasks.length} open): ${top}`);
    }
    if (habits.length > 0) {
      const doneCount = habits.length - openHabits.length;
      const pending = openHabits
        .slice(0, 3)
        .map((h) => `${h.name}${h.streak > 0 ? ` (${h.streak}d streak)` : ""}`)
        .join(", ");
      lines.push(
        `Habits today: ${doneCount}/${habits.length} done${pending ? ` · remaining: ${pending}` : ""}`
      );
    }
    if (goals.length > 0) {
      const gList = goals.map((g) => `${g.title} (${g.progress_pct}%)`).join("; ");
      lines.push(`Active goals: ${gList}`);
    }

    if (lines.length === 0) return "";
    return lines.join("\n").slice(0, maxChars);
  }

  buildHudSnapshot(deps: HudSnapshotDeps = {}): HudStateMessage {
    const now = deps.now ?? new Date();
    const nowMs = now.getTime();
    const todayKey = this.localDateKey(now);
    const { hour } = getLocalHourMinute(now, this.timeZone);

    const greeting =
      hour >= 5 && hour <= 11
        ? "Good morning"
        : hour >= 12 && hour <= 16
          ? "Good afternoon"
          : "Good evening";

    const openTasks = this.listTasks({ status: "open", limit: 50 });
    const doneToday = this.listCompletedToday(now);
    const combinedTasks: HudTask[] = [
      ...openTasks.slice(0, 6).map((t) => {
        const dueLabel = t.due_at ? formatDueLabel(t.due_at, todayKey, this.timeZone, now) : undefined;
        return {
          id: t.id,
          title: clip(t.title, 80),
          priority: t.priority,
          done: false,
          ...(dueLabel ? { due_label: dueLabel } : {}),
          ...(t.project ? { project: clip(t.project, 24) } : {}),
        };
      }),
      ...doneToday.slice(0, Math.max(0, 6 - openTasks.length)).map((t) => ({
        id: t.id,
        title: clip(t.title, 80),
        priority: t.priority,
        done: true,
        ...(t.project ? { project: clip(t.project, 24) } : {}),
      })),
    ].slice(0, 6);

    const allHabits = this.listHabits(now);
    const hudHabits: HudHabit[] = allHabits.slice(0, 6).map((h) => ({
      id: h.id,
      name: clip(h.name, 48),
      done_today: h.done_today,
      streak: h.streak,
    }));
    const habitsDoneToday = allHabits.filter((h) => h.done_today).length;

    const activeFocus = this.getActiveFocus(nowMs);
    const hudFocus: HudFocusSession | null = activeFocus
      ? {
          id: activeFocus.id,
          label: clip(activeFocus.label, 48),
          ends_at_ms: activeFocus.ends_at_ms,
          duration_sec: activeFocus.duration_sec,
        }
      : null;

    const hudTimers: HudTimer[] = this.listActiveTimers(nowMs)
      .slice(0, 6)
      .map((t) => ({
        ...t,
        label: clip(t.label, 48),
      }));

    const jobs = deps.jobs ?? this.vault.listJobs(20);
    const pendingApprovals = jobs.filter(
      (j) => j.status === "awaiting_approval" || j.status === "awaiting_answer"
    ).length;
    const runningAgents = jobs.filter((j) => j.status === "running" || j.status === "queued").length;

    const overdueTasks = this.listOverdueTasks(now);

    let headline: string;
    if (pendingApprovals > 0) {
      headline = clip(
        `${pendingApprovals} Mac ${pendingApprovals === 1 ? "agent needs" : "agents need"} your PIN`,
        56
      );
    } else if (hudFocus) {
      const remMin = Math.max(1, Math.ceil((hudFocus.ends_at_ms - nowMs) / 60_000));
      headline = clip(`Focus: ${hudFocus.label} (${remMin}m left)`, 56);
    } else if (overdueTasks.length > 0) {
      headline = clip(`Overdue: ${overdueTasks[0].title}`, 56);
    } else if (openTasks.length > 0) {
      headline = clip(`Next: ${openTasks[0].title}`, 56);
    } else if (allHabits.length > 0 && habitsDoneToday < allHabits.length) {
      const rem = allHabits.length - habitsDoneToday;
      headline = clip(`${rem} ${rem === 1 ? "habit" : "habits"} left today`, 56);
    } else {
      headline = "All clear — ready when you are";
    }

    let briefingSummary = deps.briefingSummary?.trim() || "";
    if (!briefingSummary) {
      const sumLines: string[] = [];
      if (openTasks.length > 0) {
        sumLines.push(`${openTasks.length} open ${openTasks.length === 1 ? "task" : "tasks"} · Top: ${clip(openTasks[0].title, 34)}`);
      }
      if (allHabits.length > 0) {
        sumLines.push(`Habits: ${habitsDoneToday}/${allHabits.length} done today`);
      }
      if (hudFocus) {
        const remMin = Math.max(1, Math.ceil((hudFocus.ends_at_ms - nowMs) / 60_000));
        sumLines.push(`Focus active: ${clip(hudFocus.label, 30)} (${remMin}m)`);
      }
      if (pendingApprovals > 0) {
        sumLines.push(`${pendingApprovals} Mac agent approval pending`);
      }
      briefingSummary = sumLines.length > 0 ? sumLines.slice(0, 4).join("\n") : "All clear today.";
    }

    let insight: HudInsight | null = deps.insight ?? null;
    if (!insight) {
      if (pendingApprovals > 0) {
        insight = {
          id: `ins_agent_${pendingApprovals}`,
          kind: "agent",
          title: "Agent Approval",
          body: `${pendingApprovals} Mac ${pendingApprovals === 1 ? "job" : "jobs"} waiting for your PIN.`,
          emotion: "focused",
        };
      } else if (overdueTasks.length > 0) {
        insight = {
          id: `ins_overdue_${overdueTasks[0].id}`,
          kind: "overdue",
          title: "Overdue Task",
          body: `${clip(overdueTasks[0].title, 60)} is overdue.`,
          emotion: "warning",
        };
      }
    }

    const vaultStats = this.vault.stats();
    return {
      type: "hud_state",
      version: 1,
      updated_at: now.toISOString(),
      greeting,
      headline,
      briefing_summary: briefingSummary,
      insight,
      tasks: combinedTasks,
      open_task_count: openTasks.length,
      habits: hudHabits,
      habits_done_today: habitsDoneToday,
      focus: hudFocus,
      timers: hudTimers,
      pending_approvals: pendingApprovals,
      running_agents: runningAgents,
      memory_count: this.memoryCount(),
      vault_note_count: vaultStats.total_notes,
    };
  }

  // ---- Markdown Mirrors (`vault/life/{tasks,habits,goals}.md`) -------------

  private mirrorTasksMarkdown(): void {
    try {
      const open = this.listTasks({ status: "open", limit: 200 });
      const done = this.listTasks({ status: "done", limit: 50 });
      const lines = [
        "---",
        'title: "Life Tasks"',
        'tags: ["r1", "life", "tasks"]',
        "---",
        "",
        "# Tasks",
        "",
        "## Open",
        ...(open.length > 0
          ? open.map((t) => {
              const pri = t.priority === 1 ? " [HIGH]" : t.priority === 3 ? " [LOW]" : "";
              const due = t.due_at ? ` (due: ${t.due_at})` : "";
              const proj = t.project ? ` #${t.project}` : "";
              return `- [ ] ${t.title}${pri}${due}${proj}`;
            })
          : ["_No open tasks._"]),
        "",
        "## Recently Completed",
        ...(done.length > 0
          ? done.slice(0, 25).map((t) => `- [x] ${t.title}`)
          : ["_None yet._"]),
        "",
      ];
      writeFileAtomic(path.join(this.lifeDir, "tasks.md"), lines.join("\n"));
    } catch {
      // non-fatal mirror
    }
  }

  private mirrorHabitsMarkdown(now = new Date()): void {
    try {
      const habits = this.listHabits(now);
      const lines = [
        "---",
        'title: "Life Habits"',
        'tags: ["r1", "life", "habits"]',
        "---",
        "",
        "# Habits",
        "",
        ...(habits.length > 0
          ? habits.map(
              (h) =>
                `- [${h.done_today ? "x" : " "}] ${h.name} (${h.cadence}) — streak: ${h.streak}d, best: ${h.best_streak}d${h.last_done_date ? `, last: ${h.last_done_date}` : ""}`
            )
          : ["_No habits tracked yet._"]),
        "",
      ];
      writeFileAtomic(path.join(this.lifeDir, "habits.md"), lines.join("\n"));
    } catch {
      // non-fatal mirror
    }
  }

  private mirrorGoalsMarkdown(): void {
    try {
      const goals = this.listGoals("all");
      const lines = [
        "---",
        'title: "Life Goals"',
        'tags: ["r1", "life", "goals"]',
        "---",
        "",
        "# Goals",
        "",
        ...(goals.length > 0
          ? goals.map(
              (g) =>
                `- [${g.status === "done" ? "x" : " "}] **${g.title}** (${g.domain}) — ${g.progress_pct}%${g.next_milestone ? ` · Next: ${g.next_milestone}` : ""}`
            )
          : ["_No goals tracked yet._"]),
        "",
      ];
      writeFileAtomic(path.join(this.lifeDir, "goals.md"), lines.join("\n"));
    } catch {
      // non-fatal mirror
    }
  }

  // ---- Row mappers & normalizers -------------------------------------------

  private normalizeDomain(raw?: string): GoalDomain {
    const s = (raw || "").trim().toLowerCase();
    if (s === "work" || s === "health" || s === "personal" || s === "learning") return s;
    return "personal";
  }

  private normalizeMemoryCategory(raw?: string): MemoryCategory {
    const s = (raw || "").trim().toLowerCase();
    if (s === "preference" || s === "person" || s === "fact" || s === "routine") return s;
    return "fact";
  }

  private rowToTask(r: Record<string, unknown>): LifeTask {
    return {
      id: String(r.id),
      title: String(r.title),
      priority: normalizePriority(Number(r.priority)),
      status: (String(r.status) as TaskStatus) || "open",
      due_at: r.due_at ? String(r.due_at) : null,
      project: r.project ? String(r.project) : null,
      created_at: String(r.created_at),
      completed_at: r.completed_at ? String(r.completed_at) : null,
    };
  }

  private rowToHabit(r: Record<string, unknown>, todayKey: string): LifeHabit {
    const cadence: HabitCadence = String(r.cadence) === "weekday" ? "weekday" : "daily";
    const lastDone = r.last_done_date ? String(r.last_done_date) : null;
    const rawStreak = Number(r.streak ?? 0);
    const effectiveStreak = isStreakAlive(lastDone, todayKey, cadence) ? rawStreak : 0;
    return {
      id: String(r.id),
      name: String(r.name),
      cadence,
      streak: effectiveStreak,
      best_streak: Number(r.best_streak ?? 0),
      last_done_date: lastDone,
      created_at: String(r.created_at),
      done_today: lastDone === todayKey,
    };
  }

  private rowToGoal(r: Record<string, unknown>): LifeGoal {
    return {
      id: String(r.id),
      title: String(r.title),
      domain: this.normalizeDomain(String(r.domain)),
      progress_pct: Number(r.progress_pct ?? 0),
      next_milestone: r.next_milestone ? String(r.next_milestone) : null,
      status: String(r.status) === "done" ? "done" : "active",
      updated_at: String(r.updated_at),
    };
  }

  private rowToFocus(r: Record<string, unknown>): LifeFocusSession {
    return {
      id: String(r.id),
      label: String(r.label),
      started_at_ms: Number(r.started_at_ms),
      ends_at_ms: Number(r.ends_at_ms),
      duration_sec: Number(r.duration_sec),
      status: (String(r.status) as FocusStatus) || "active",
    };
  }

  private rowToMemory(r: Record<string, unknown>): LifeMemory {
    return {
      id: String(r.id),
      category: this.normalizeMemoryCategory(String(r.category)),
      content: String(r.content),
      created_at: String(r.created_at),
    };
  }
}

export type { EdisonEmotion };
