import dns from "node:dns/promises";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import type { AgentJob, R1Mode } from "../../../shared/protocol.js";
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
  mcp: McpManager;
  enqueueAgentJob: (prompt: string, worker?: string, workspace?: string) => AgentJob;
  webSearchFn?: (query: string) => Promise<string>;
  embedTextFn?: (text: string) => Promise<{ model: string; values: number[] } | null>;
  dailyDigestFn?: (dateStr?: string) => Promise<VaultNote>;
  setTimerFn?: (label: string, durationSec: number) => { id: string; label: string; duration_sec: number; fire_at_ms: number };
  cancelTimerFn?: (id?: string) => { cancelled: boolean };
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
          "Queue a coding, repository, macOS desk control, or local research task for the user's Mac bridge daemon. Only call in AGENTS mode or when the user explicitly asks to run a Mac agent.",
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
        const res = this.deps.vault.appendProfileFact(fact);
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
        const secs = Math.max(1, Math.min(86400, Math.round(Number(args.duration_seconds || 0))));
        if (!secs) return { ok: false, error: "invalid_duration" };
        const t = this.deps.setTimerFn(label, secs);
        return { ok: true, ...t };
      }

      if (name === "cancel_timer") {
        if (!this.deps.cancelTimerFn) return { ok: false, error: "timer_unavailable" };
        const id = typeof args.id === "string" && args.id.trim() ? args.id.trim() : undefined;
        return { ok: true, ...this.deps.cancelTimerFn(id) };
      }

      if (name === "fetch_url") {
        const rawUrl = String(args.url || "").trim();
        // Counted as soon as the request goes out: the host saw it even if the reply fails.
        return safeFetchPublicText(rawUrl, (host) => this.deps.onFetchHost?.(host));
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
