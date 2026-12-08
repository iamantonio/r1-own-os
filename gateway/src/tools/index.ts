import dns from "node:dns/promises";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import type { AgentJob, R1Mode } from "../../../shared/protocol.js";
import type { LifeOsStore } from "../life_os.js";
import type { VaultFolder, VaultNote, VaultStore } from "../vault.js";
import type { McpManager } from "./mcp.js";

export interface ToolContext {
  mode: R1Mode;
  jpegImage?: Buffer;
  savedVaultNotes: string[];
  queuedJobIds: string[];
  onToolStatus?: (tool: string, label: string) => void;
}

export interface ToolDeclaration {
  name: string;
  description: string;
  parameters: Record<string, unknown>;
}

export interface ToolRuntimeDeps {
  vault: VaultStore;
  lifeOs?: LifeOsStore;
  mcp: McpManager;
  enqueueAgentJob: (prompt: string, worker?: string, workspace?: string) => AgentJob;
  webSearchFn?: (query: string) => Promise<string>;
  embedTextFn?: (text: string) => Promise<{ model: string; values: number[] } | null>;
  dailyDigestFn?: (dateStr?: string) => Promise<VaultNote>;
  setTimerFn?: (label: string, durationSec: number) => { id: string; label: string; duration_sec: number; fire_at_ms: number };
  cancelTimerFn?: (id?: string) => { cancelled: boolean };
  /** Capture a photo from the R1 camera mid-turn (zero-mode vision). */
  captureVisionFn?: (facing: "rear" | "front") => Promise<{ ok: boolean; jpeg?: Buffer; error?: string }>;
  /** Called whenever a tool mutates Life-OS, Vault, timers, or agent jobs so the HUD refreshes. */
  onHudMutated?: () => void;
  /** Called with the hostname of every page fetch_url requests (privacy page). */
  onFetchHost?: (host: string) => void;
  /** Worker names the connected Mac bridge reported, for the queue_agent_job tool description. */
  listWorkers?: () => string[];
}

/**
 * Central tool registry combining built-in Gateway tools (Google Search grounding, Vault R/W,
 * Mac Agent queue, safe web fetch) with dynamic MCP stdio servers from gateway/mcp.json.
 */
export class ToolRegistry {
  private readonly deps: ToolRuntimeDeps;

  constructor(deps: ToolRuntimeDeps) {
    this.deps = deps;
  }

  /** Tells the model which workers the connected Mac bridge actually has. */
  private workerDescription(): string {
    const live = this.deps.listWorkers?.() ?? [];
    if (live.length === 0) return "Worker name (e.g. 'default', 'claude', 'codex', 'mac-control')";
    return `Worker name. Available on the user's Mac: ${live.map((w) => `'${w}'`).join(", ")}. ` +
      "Use the one the user names (e.g. 'antigravity' when they say Antigravity); otherwise omit for 'default'.";
  }

  getDeclarations(): ToolDeclaration[] {
    const builtins: ToolDeclaration[] = [
      {
        name: "web_search",
        description:
          "Search the live web via Google Search for current weather, news, sports scores, business hours, prices, recent events, or factual lookups.",
        parameters: {
          type: "object",
          properties: {
            query: { type: "string", description: "Concise search query" },
          },
          required: ["query"],
        },
      },
      {
        name: "vault_search",
        description:
          "Search the user's personal Markdown Vault (past voice memos, vision captures, agent logs, and personal memory notes).",
        parameters: {
          type: "object",
          properties: {
            query: { type: "string", description: "Keywords or topic to search in the user's personal vault" },
            limit: { type: "integer", description: "Max notes to return (default 5)" },
          },
          required: ["query"],
        },
      },
      {
        name: "vault_save",
        description:
          "Save a brand-new structured note to the user's personal Markdown Vault. Use folder='memos' for voice memos, 'vision' for receipts/whiteboards/photos worth keeping, and 'memory' for detailed reference memories.",
        parameters: {
          type: "object",
          properties: {
            folder: { type: "string", enum: ["memos", "vision", "memory", "lists"] },
            title: { type: "string", description: "Short 2-6 word title" },
            body: { type: "string", description: "Clean Markdown note body" },
            tags: { type: "array", items: { type: "string" }, description: "Short lowercase tags" },
          },
          required: ["folder", "title", "body"],
        },
      },
      {
        name: "vault_append",
        description:
          "Append one or more items/lines to an existing note or checklist (creates it if missing). Ideal for shopping lists, groceries, todos, packing lists (folder='lists', checklist=true).",
        parameters: {
          type: "object",
          properties: {
            folder: { type: "string", enum: ["lists", "memos", "memory"] },
            title: { type: "string", description: "List or note name, e.g. 'Groceries' or 'Todos'" },
            items: { type: "array", items: { type: "string" }, description: "Items or lines to append" },
            checklist: { type: "boolean", description: "Format items as interactive Markdown checkboxes (- [ ] item)" },
          },
          required: ["title", "items"],
        },
      },
      {
        name: "profile_remember",
        description:
          "Save a concise lasting personal fact, preference, or recurring context about the user to vault/memory/profile.md so Edison remembers it across all future conversations.",
        parameters: {
          type: "object",
          properties: {
            fact: { type: "string", description: "Single crisp sentence describing the user preference or fact" },
          },
          required: ["fact"],
        },
      },
      {
        name: "daily_digest",
        description:
          "Generate or refresh today's Daily Digest summarizing all memos, vision captures, lists, and agent jobs from today.",
        parameters: {
          type: "object",
          properties: {
            date: { type: "string", description: "Optional YYYY-MM-DD date (defaults to today)" },
          },
        },
      },
      {
        name: "queue_agent_job",
        description:
          "Queue a coding, repository, macOS desk control, or local research task for the user's Mac bridge daemon. Can be called from ANY mode whenever the user explicitly asks to run a Mac agent or coding task (held for 4-digit PIN approval on the R1).",
        parameters: {
          type: "object",
          properties: {
            prompt: { type: "string", description: "Actionable task prompt for the Mac agent" },
            worker: { type: "string", description: this.workerDescription() },
            workspace: { type: "string", description: "Optional named workspace/repo configured on Mac bridge" },
          },
          required: ["prompt"],
        },
      },
      {
        name: "set_timer",
        description:
          "Set a native countdown timer or timed reminder on the Rabbit R1 hardware (e.g. 'set a 5 minute pasta timer' or 'remind me in 20 minutes to call Alex').",
        parameters: {
          type: "object",
          properties: {
            label: { type: "string", description: "Short timer or reminder label, e.g. 'Pasta' or 'Call Alex'" },
            duration_seconds: { type: "integer", description: "Duration in seconds (e.g. 300 for 5 minutes)" },
          },
          required: ["label", "duration_seconds"],
        },
      },
      {
        name: "cancel_timer",
        description: "Cancel active timer(s) on the Rabbit R1 hardware.",
        parameters: {
          type: "object",
          properties: {
            id: { type: "string", description: "Optional timer ID; omit to cancel all active timers" },
          },
        },
      },
      {
        name: "fetch_url",
        description: "Fetch plain text from a public HTTP(S) web URL when the user asks about a specific webpage.",
        parameters: {
          type: "object",
          properties: {
            url: { type: "string", description: "Full https:// URL to fetch" },
          },
          required: ["url"],
        },
      },
      {
        name: "task_manage",
        description:
          "Manage the user's prioritized personal tasks (add, complete, list, reprioritize, delete). Updates the R1 Living HUD and mirrors to vault/life/tasks.md.",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["add", "complete", "list", "reprioritize", "delete"] },
            title: { type: "string", description: "Task title (for add, or fuzzy lookup for complete/reprioritize/delete)" },
            task_id: { type: "string", description: "Optional task ID" },
            priority: { type: "string", enum: ["high", "medium", "low"], description: "Task priority (default medium)" },
            due_at: { type: "string", description: "Optional ISO date/time or short due string (e.g. 2026-05-02)" },
            project: { type: "string", description: "Optional project tag" },
          },
          required: ["action"],
        },
      },
      {
        name: "habit_manage",
        description:
          "Track daily or weekday personal habits and streaks (checkin, add, list). Updates the R1 Living HUD and mirrors to vault/life/habits.md.",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["checkin", "add", "list"] },
            name: { type: "string", description: "Habit name (e.g. 'Workout', 'Meditate', 'Read 20m')" },
            cadence: { type: "string", enum: ["daily", "weekday"], description: "Habit cadence (default daily)" },
          },
          required: ["action"],
        },
      },
      {
        name: "goal_manage",
        description:
          "Track longer-term personal goals across work, health, personal, or learning domains (add, update, list).",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["add", "update", "list"] },
            title: { type: "string", description: "Goal title" },
            goal_id: { type: "string", description: "Optional goal ID" },
            domain: { type: "string", enum: ["work", "health", "personal", "learning"] },
            progress_pct: { type: "integer", description: "Progress percentage 0..100" },
            next_milestone: { type: "string", description: "Next concrete milestone" },
          },
          required: ["action"],
        },
      },
      {
        name: "focus_manage",
        description:
          "Start, stop, or inspect a timed Focus / Pomodoro session (syncs with the Rabbit R1 hardware timer and Living HUD).",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["start", "stop", "status"] },
            label: { type: "string", description: "What the user is focusing on (default 'Deep Focus')" },
            duration_minutes: { type: "integer", description: "Duration in minutes (default 25)" },
          },
          required: ["action"],
        },
      },
      {
        name: "memory_manage",
        description:
          "Remember, list, or forget lasting personal facts, preferences, people, or routines about the user.",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["remember", "list", "forget"] },
            category: { type: "string", enum: ["preference", "person", "fact", "routine"] },
            content: { type: "string", description: "Concise fact or preference to remember (or text to forget)" },
            memory_id: { type: "string", description: "Optional memory ID for forget" },
          },
          required: ["action"],
        },
      },
      {
        name: "r1_capture_vision",
        description:
          "Capture a fresh camera frame from the Rabbit R1 rotating camera when the user asks you to look at, read, or inspect something without an image attached yet.",
        parameters: {
          type: "object",
          properties: {
            facing: { type: "string", enum: ["rear", "front"], description: "Camera direction (default rear)" },
            reason: { type: "string", description: "Short reason for taking the photo" },
          },
        },
      },
    ];

    const mcpDecls: ToolDeclaration[] = this.deps.mcp.listTools().map((t) => ({
      name: t.fullName,
      description: t.description,
      parameters: t.inputSchema,
    }));

    return [...builtins, ...mcpDecls];
  }

  statusLabelFor(toolName: string): string {
    switch (toolName) {
      case "web_search":
        return "SEARCHING WEB…";
      case "vault_search":
        return "CHECKING VAULT…";
      case "vault_save":
        return "SAVING TO VAULT…";
      case "vault_append":
        return "UPDATING LIST…";
      case "profile_remember":
        return "UPDATING MEMORY…";
      case "daily_digest":
        return "BUILDING DIGEST…";
      case "set_timer":
        return "SETTING TIMER…";
      case "cancel_timer":
        return "CANCELLING TIMER…";
      case "queue_agent_job":
        return "QUEUEING AGENT…";
      case "fetch_url":
        return "READING PAGE…";
      case "task_manage":
        return "UPDATING TASKS…";
      case "habit_manage":
        return "UPDATING HABITS…";
      case "goal_manage":
        return "UPDATING GOALS…";
      case "focus_manage":
        return "UPDATING FOCUS…";
      case "memory_manage":
        return "UPDATING MEMORY…";
      case "r1_capture_vision":
        return "CAPTURING CAMERA…";
      default:
        if (this.deps.mcp.hasTool(toolName)) {
          return `TOOL · ${this.deps.mcp.getServerName(toolName).toUpperCase()}…`;
        }
        return "RUNNING TOOL…";
    }
  }

  async execute(name: string, args: Record<string, unknown>, ctx: ToolContext): Promise<Record<string, unknown>> {
    ctx.onToolStatus?.(name, this.statusLabelFor(name));
    try {
      if (name === "web_search") {
        const query = String(args.query || "").trim();
        if (!query) return { ok: false, error: "empty_query" };
        if (!this.deps.webSearchFn) return { ok: false, error: "web_search_unavailable" };
        const answer = await this.deps.webSearchFn(query);
        return { ok: true, query, summary: answer };
      }

      if (name === "vault_search") {
        const query = String(args.query || "").trim();
        const limit = Math.max(1, Math.min(10, Number(args.limit || 5)));
        const qEmb = this.deps.embedTextFn ? await this.deps.embedTextFn(query) : null;
        const notes = this.deps.vault.hybridSearch(query, qEmb?.values ?? null, limit).map((n) => ({
          id: n.id,
          rel_path: n.relPath,
          folder: n.folder,
          title: n.title,
          created_at: n.createdAt,
          tags: n.tags,
          excerpt: n.body.slice(0, 500),
        }));
        return { ok: true, count: notes.length, notes };
      }

      if (name === "vault_save") {
        const folderRaw = String(args.folder || "memos");
        const folder: VaultFolder =
          folderRaw === "vision" || folderRaw === "memory" || folderRaw === "lists" ? folderRaw : "memos";
        const title = String(args.title || "Note").trim().slice(0, 80);
        const body = String(args.body || "").trim();
        const tags = Array.isArray(args.tags) ? args.tags.map((t) => String(t)) : [];
        const saved = this.deps.vault.saveNote({
          folder,
          title,
          body,
          tags,
          imageBytes: folder === "vision" ? ctx.jpegImage : undefined,
          sourceMode: ctx.mode,
        });
        ctx.savedVaultNotes.push(saved.relPath);
        this.deps.onHudMutated?.();
        return { ok: true, id: saved.id, rel_path: saved.relPath, title: saved.title };
      }

      if (name === "vault_append") {
        const folderRaw = String(args.folder || "lists");
        const folder: VaultFolder = folderRaw === "memos" || folderRaw === "memory" ? folderRaw : "lists";
        const title = String(args.title || "List").trim().slice(0, 80);
        const items = Array.isArray(args.items)
          ? args.items.map((x) => String(x)).filter((s) => s.trim().length > 0)
          : [];
        const isChecklist = args.checklist !== undefined ? Boolean(args.checklist) : folder === "lists";
        if (items.length === 0) return { ok: false, error: "missing_items" };
        const updated = this.deps.vault.appendToNote({ folder, title, items, isChecklist });
        ctx.savedVaultNotes.push(updated.relPath);
        this.deps.onHudMutated?.();
        return {
          ok: true,
          id: updated.id,
          rel_path: updated.relPath,
          title: updated.title,
          checklist_count: updated.checklist?.length ?? 0,
        };
      }

      if (name === "profile_remember") {
        const fact = String(args.fact || "").trim();
        if (!fact) return { ok: false, error: "empty_fact" };
        if (this.deps.lifeOs) {
          const r = this.deps.lifeOs.remember({ content: fact, category: "fact" });
          this.deps.onHudMutated?.();
          return { ok: true, path: "memory/profile.md", added: r.added, memory_id: r.memory.id };
        }
        const res = this.deps.vault.appendProfileFact(fact);
        this.deps.onHudMutated?.();
        return { ok: true, ...res };
      }

      if (name === "daily_digest") {
        if (!this.deps.dailyDigestFn) return { ok: false, error: "digest_unavailable" };
        const dateStr = typeof args.date === "string" && /^\d{4}-\d{2}-\d{2}$/.test(args.date) ? args.date : undefined;
        const note = await this.deps.dailyDigestFn(dateStr);
        ctx.savedVaultNotes.push(note.relPath);
        return { ok: true, id: note.id, rel_path: note.relPath, title: note.title, body: note.body };
      }

      if (name === "queue_agent_job") {
        const prompt = String(args.prompt || "").trim();
        const worker = String(args.worker || "default").trim() || "default";
        const workspace = typeof args.workspace === "string" && args.workspace.trim() ? args.workspace.trim() : undefined;
        if (!prompt) return { ok: false, error: "empty_prompt" };
        const job = this.deps.enqueueAgentJob(prompt, worker, workspace);
        ctx.queuedJobIds.push(job.job_id);
        return { ok: true, job_id: job.job_id, status: job.status, workspace: job.workspace, summary: job.summary };
      }

      if (name === "set_timer") {
        if (!this.deps.setTimerFn) return { ok: false, error: "timer_unavailable" };
        const label = String(args.label || "Timer").trim().slice(0, 48) || "Timer";
        const rawSecs = Number(args.duration_seconds);
        if (!Number.isFinite(rawSecs) || rawSecs <= 0) return { ok: false, error: "invalid_duration" };
        const secs = Math.max(1, Math.min(86400, Math.round(rawSecs)));
        const t = this.deps.setTimerFn(label, secs);
        this.deps.lifeOs?.trackTimer(t);
        this.deps.onHudMutated?.();
        return { ok: true, ...t };
      }

      if (name === "cancel_timer") {
        if (!this.deps.cancelTimerFn) return { ok: false, error: "timer_unavailable" };
        const id = typeof args.id === "string" && args.id.trim() ? args.id.trim() : undefined;
        const out = this.deps.cancelTimerFn(id);
        this.deps.lifeOs?.cancelTimer(id);
        this.deps.onHudMutated?.();
        return { ok: true, ...out };
      }

      if (name === "fetch_url") {
        const rawUrl = String(args.url || "").trim();
        // Counted as soon as the request goes out: the host saw it even if the reply fails.
        return safeFetchPublicText(rawUrl, (host) => this.deps.onFetchHost?.(host));
      }

      if (name === "task_manage") {
        if (!this.deps.lifeOs) return { ok: false, error: "life_os_unavailable" };
        const action = String(args.action || "list").trim().toLowerCase();
        if (action === "list") {
          const tasks = this.deps.lifeOs.listTasks({ status: "open", limit: 15 });
          return { ok: true, count: tasks.length, tasks };
        }
        if (action === "add") {
          const title = String(args.title || "").trim();
          if (!title) return { ok: false, error: "missing_title" };
          const task = this.deps.lifeOs.addTask({
            title,
            priority: typeof args.priority === "string" ? args.priority : undefined,
            due_at: typeof args.due_at === "string" ? args.due_at : undefined,
            project: typeof args.project === "string" ? args.project : undefined,
          });
          this.deps.onHudMutated?.();
          return { ok: true, task };
        }
        const target = String(args.task_id || args.title || "").trim();
        if (!target) return { ok: false, error: "missing_task_target" };
        if (action === "complete") {
          const done = this.deps.lifeOs.completeTask(target);
          if (!done) return { ok: false, error: "task_not_found" };
          this.deps.onHudMutated?.();
          return { ok: true, task: done };
        }
        if (action === "reprioritize") {
          const updated = this.deps.lifeOs.reprioritizeTask(target, String(args.priority || "medium"));
          if (!updated) return { ok: false, error: "task_not_found" };
          this.deps.onHudMutated?.();
          return { ok: true, task: updated };
        }
        if (action === "delete") {
          const deleted = this.deps.lifeOs.deleteTask(target);
          if (!deleted) return { ok: false, error: "task_not_found" };
          this.deps.onHudMutated?.();
          return { ok: true, deleted: true };
        }
        return { ok: false, error: `unknown_action: ${action}` };
      }

      if (name === "habit_manage") {
        if (!this.deps.lifeOs) return { ok: false, error: "life_os_unavailable" };
        const action = String(args.action || "list").trim().toLowerCase();
        if (action === "list") {
          const habits = this.deps.lifeOs.listHabits();
          return { ok: true, count: habits.length, habits };
        }
        const habitName = String(args.name || "").trim();
        if (!habitName) return { ok: false, error: "missing_habit_name" };
        if (action === "add") {
          const cadence = String(args.cadence || "daily") === "weekday" ? "weekday" : "daily";
          const habit = this.deps.lifeOs.addHabit({ name: habitName, cadence });
          this.deps.onHudMutated?.();
          return { ok: true, habit };
        }
        if (action === "checkin") {
          let res = this.deps.lifeOs.checkinHabit(habitName);
          if (!res) {
            const created = this.deps.lifeOs.addHabit({
              name: habitName,
              cadence: String(args.cadence || "daily") === "weekday" ? "weekday" : "daily",
            });
            res = this.deps.lifeOs.checkinHabit(created.id);
          }
          this.deps.onHudMutated?.();
          return { ok: true, ...res };
        }
        return { ok: false, error: `unknown_action: ${action}` };
      }

      if (name === "goal_manage") {
        if (!this.deps.lifeOs) return { ok: false, error: "life_os_unavailable" };
        const action = String(args.action || "list").trim().toLowerCase();
        if (action === "list") {
          const goals = this.deps.lifeOs.listGoals("active");
          return { ok: true, count: goals.length, goals };
        }
        if (action === "add") {
          const title = String(args.title || "").trim();
          if (!title) return { ok: false, error: "missing_title" };
          const goal = this.deps.lifeOs.addGoal({
            title,
            domain: typeof args.domain === "string" ? args.domain : undefined,
            progress_pct: args.progress_pct !== undefined ? Number(args.progress_pct) : 0,
            next_milestone: typeof args.next_milestone === "string" ? args.next_milestone : undefined,
          });
          this.deps.onHudMutated?.();
          return { ok: true, goal };
        }
        if (action === "update") {
          const target = String(args.goal_id || args.title || "").trim();
          if (!target) return { ok: false, error: "missing_goal_target" };
          const updated = this.deps.lifeOs.updateGoal(target, {
            domain: typeof args.domain === "string" ? args.domain : undefined,
            progress_pct: args.progress_pct !== undefined ? Number(args.progress_pct) : undefined,
            next_milestone: typeof args.next_milestone === "string" ? args.next_milestone : undefined,
          });
          if (!updated) return { ok: false, error: "goal_not_found" };
          this.deps.onHudMutated?.();
          return { ok: true, goal: updated };
        }
        return { ok: false, error: `unknown_action: ${action}` };
      }

      if (name === "focus_manage") {
        if (!this.deps.lifeOs) return { ok: false, error: "life_os_unavailable" };
        const action = String(args.action || "status").trim().toLowerCase();
        if (action === "status") {
          const active = this.deps.lifeOs.getActiveFocus();
          return { ok: true, active };
        }
        if (action === "start") {
          const label = String(args.label || "Deep Focus").trim().slice(0, 48) || "Deep Focus";
          const mins = Math.max(1, Math.min(240, Math.round(Number(args.duration_minutes || 25))));
          const secs = mins * 60;
          const session = this.deps.lifeOs.startFocus(label, secs);
          if (this.deps.setTimerFn) {
            const t = this.deps.setTimerFn(`Focus: ${label}`, secs);
            this.deps.lifeOs.trackTimer(t);
          }
          this.deps.onHudMutated?.();
          return { ok: true, focus: session };
        }
        if (action === "stop") {
          const stopped = this.deps.lifeOs.stopFocus("cancelled");
          const focusTimerIds = this.deps.lifeOs.cancelFocusTimers();
          for (const tid of focusTimerIds) {
            this.deps.cancelTimerFn?.(tid);
          }
          this.deps.onHudMutated?.();
          return { ok: true, stopped };
        }
        return { ok: false, error: `unknown_action: ${action}` };
      }

      if (name === "memory_manage") {
        if (!this.deps.lifeOs) return { ok: false, error: "life_os_unavailable" };
        const action = String(args.action || "list").trim().toLowerCase();
        if (action === "list") {
          const memories = this.deps.lifeOs.listMemories(25);
          return { ok: true, count: memories.length, memories };
        }
        if (action === "remember") {
          const content = String(args.content || "").trim();
          if (!content) return { ok: false, error: "empty_content" };
          const r = this.deps.lifeOs.remember({
            category: typeof args.category === "string" ? args.category : "fact",
            content,
          });
          this.deps.onHudMutated?.();
          return { ok: true, ...r };
        }
        if (action === "forget") {
          const target = String(args.memory_id || args.content || "").trim();
          if (!target) return { ok: false, error: "missing_memory_target" };
          const ok = this.deps.lifeOs.forgetMemory(target);
          this.deps.onHudMutated?.();
          return { ok, forgotten: ok };
        }
        return { ok: false, error: `unknown_action: ${action}` };
      }

      if (name === "r1_capture_vision") {
        if (!this.deps.captureVisionFn) return { ok: false, error: "vision_capture_unavailable" };
        const facing = String(args.facing || "rear") === "front" ? "front" : "rear";
        const cap = await this.deps.captureVisionFn(facing);
        if (!cap.ok || !cap.jpeg) return { ok: false, error: cap.error || "camera_capture_failed" };
        ctx.jpegImage = cap.jpeg;
        return { ok: true, facing, bytes: cap.jpeg.length, note: "Captured fresh camera image." };
      }

      if (this.deps.mcp.hasTool(name)) {
        const result = await this.deps.mcp.callTool(name, args);
        return { ok: true, result };
      }

      return { ok: false, error: `unknown_tool: ${name}` };
    } catch (err) {
      return { ok: false, error: (err as Error).message || "tool_failed" };
    }
  }
}

export function isPrivateIp(ip: string): boolean {
  // IPv4-mapped IPv6 (::ffff:127.0.0.1) is the IPv4 address in disguise.
  const low0 = ip.toLowerCase().replace(/^\[|\]$/g, "");
  // ::ffff:a.b.c.d (mapped) and the deprecated ::a.b.c.d (compatible), dotted or hex.
  const mapped = low0.match(/^::(?:ffff:)?(\d+\.\d+\.\d+\.\d+)$/);
  const mappedHex = low0.match(/^::(?:ffff:)?([0-9a-f]{1,4}):([0-9a-f]{1,4})$/);
  if (mapped) ip = mapped[1];
  else if (mappedHex) {
    const hi = parseInt(mappedHex[1], 16);
    const lo = parseInt(mappedHex[2], 16);
    ip = `${hi >> 8}.${hi & 255}.${lo >> 8}.${lo & 255}`;
  } else ip = low0;
  if (net.isIPv4(ip)) {
    const p = ip.split(".").map(Number);
    if (p[0] === 10 || p[0] === 127 || p[0] === 0) return true;
    if (p[0] === 169 && p[1] === 254) return true;
    if (p[0] === 172 && p[1] >= 16 && p[1] <= 31) return true;
    if (p[0] === 192 && p[1] === 168) return true;
    if (p[0] === 100 && p[1] >= 64 && p[1] <= 127) return true; // CGNAT / Tailscale
    if (p[0] === 198 && (p[1] === 18 || p[1] === 19)) return true; // benchmarking
    if (p[0] >= 224) return true; // multicast + reserved
    return false;
  }
  const low = ip.toLowerCase();
  return (
    low === "::1" || low === "::" || low.startsWith("fc") || low.startsWith("fd") ||
    /^fe[89a-f]/.test(low) || // fe80::/10 link-local and fec0::/10 site-local
    low.startsWith("ff") || low.startsWith("::ffff:") ||
    low.startsWith("64:ff9b:") // NAT64: reaches IPv4 space through a translator
  );
}

const MAX_FETCH_BYTES = 512 * 1024;

/**
 * GET over a connection pinned to an address that was already vetted, so a
 * second DNS answer (rebinding) can't send the request somewhere private.
 * Body capped at MAX_FETCH_BYTES; redirects are not followed.
 */
export function fetchPinned(u: URL, address: string, family: number): Promise<{ status: number; body: string }> {
  return new Promise((resolve, reject) => {
    const mod = u.protocol === "https:" ? https : http;
    const req = mod.request(
      {
        protocol: u.protocol,
        hostname: u.hostname,
        port: u.port || undefined,
        path: `${u.pathname}${u.search}`,
        method: "GET",
        headers: { "User-Agent": "R1-Gateway/0.6", Accept: "text/html,text/plain;q=0.9,*/*;q=0.5" },
        // Node's autoSelectFamily asks with { all: true } and expects an array.
        lookup: ((_host: string, opts: { all?: boolean }, cb: (...args: unknown[]) => void) =>
          opts && opts.all ? cb(null, [{ address, family }]) : cb(null, address, family)) as never,
        timeout: 8000,
      },
      (res) => {
        const chunks: Buffer[] = [];
        let total = 0;
        res.on("data", (c: Buffer) => {
          total += c.length;
          if (total > MAX_FETCH_BYTES) {
            req.destroy();
            resolve({ status: res.statusCode || 0, body: Buffer.concat(chunks).toString("utf8") });
            return;
          }
          chunks.push(c);
        });
        res.on("end", () => resolve({ status: res.statusCode || 0, body: Buffer.concat(chunks).toString("utf8") }));
        res.on("error", reject);
      }
    );
    req.on("timeout", () => req.destroy(new Error("timeout")));
    req.on("error", reject);
    req.end();
  });
}

/** @param onSend called with the host right before a request that passed every check goes out */
export async function safeFetchPublicText(rawUrl: string, onSend?: (host: string) => void): Promise<Record<string, unknown>> {
  let u: URL;
  try {
    u = new URL(rawUrl);
  } catch {
    return { ok: false, error: "invalid_url" };
  }
  if (u.protocol !== "https:" && u.protocol !== "http:") {
    return { ok: false, error: "unsupported_protocol" };
  }
  if (u.hostname === "localhost" || u.hostname.endsWith(".local") || u.hostname.endsWith(".ts.net")) {
    return { ok: false, error: "blocked_private_host" };
  }
  // IP literals are checked as-is; names are resolved once and that answer is pinned.
  const host = u.hostname.replace(/^\[|\]$/g, "");
  let addrs: Array<{ address: string; family: number }>;
  if (net.isIP(host)) {
    addrs = [{ address: host, family: net.isIP(host) }];
  } else {
    try {
      addrs = await dns.lookup(host, { all: true });
    } catch {
      return { ok: false, error: "dns_failed" };
    }
  }
  if (addrs.length === 0 || addrs.some((a) => isPrivateIp(a.address))) {
    return { ok: false, error: "blocked_private_ip" };
  }

  try {
    try {
      onSend?.(u.hostname);
    } catch {}
    const res = await fetchPinned(u, addrs[0].address, addrs[0].family);
    if (res.status < 200 || res.status >= 300) return { ok: false, error: `http_${res.status}` };
    const html = res.body;
    const text = html
      .replace(/<script[\s\S]*?<\/script>/gi, " ")
      .replace(/<style[\s\S]*?<\/style>/gi, " ")
      .replace(/<[^>]+>/g, " ")
      .replace(/\s+/g, " ")
      .trim()
      .slice(0, 5000);
    return { ok: true, url: u.toString(), text };
  } catch (err) {
    return { ok: false, error: `fetch_failed: ${(err as Error).message}` };
  }
}
