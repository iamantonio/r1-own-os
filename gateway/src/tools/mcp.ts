import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import fs from "node:fs";
import readline from "node:readline";
import { childEnv } from "../child_env.js";
import { guardChild } from "../proc_guard.js";

export interface McpServerConfig {
  command: string;
  args?: string[];
  env?: Record<string, string>;
  disabled?: boolean;
}

export interface McpConfigFile {
  mcpServers?: Record<string, McpServerConfig>;
}

export interface McpToolDef {
  fullName: string;
  serverName: string;
  toolName: string;
  description: string;
  inputSchema: Record<string, unknown>;
}

interface PendingRpc {
  resolve: (val: unknown) => void;
  reject: (err: Error) => void;
  timer: ReturnType<typeof setTimeout>;
}

class StdioMcpClient {
  readonly serverName: string;
  private readonly cfg: McpServerConfig;
  private proc: ChildProcessWithoutNullStreams | null = null;
  private nextId = 1;
  private pending = new Map<number, PendingRpc>();
  tools: McpToolDef[] = [];

  constructor(serverName: string, cfg: McpServerConfig) {
    this.serverName = serverName;
    this.cfg = cfg;
  }

  async start(): Promise<void> {
    const proc = spawn(this.cfg.command, this.cfg.args ?? [], {
      // Only the basics plus what mcp.json lists under "env" for this server.
      env: childEnv([], this.cfg.env ?? {}),
      stdio: ["pipe", "pipe", "pipe"],
    });
    guardChild(proc, `mcp:${this.serverName}`);
    this.proc = proc;

    const rl = readline.createInterface({ input: proc.stdout });
    rl.on("line", (line) => {
      const trimmed = line.trim();
      if (!trimmed || !trimmed.startsWith("{")) return;
      try {
        const msg = JSON.parse(trimmed) as { id?: number; result?: unknown; error?: { message?: string } };
        if (typeof msg.id === "number") {
          const p = this.pending.get(msg.id);
          if (p) {
            this.pending.delete(msg.id);
            clearTimeout(p.timer);
            if (msg.error) p.reject(new Error(msg.error.message || "MCP error"));
            else p.resolve(msg.result);
          }
        }
      } catch {}
    });

    proc.stderr.on("data", (d: Buffer) => {
      const text = d.toString("utf8").trim();
      if (text) console.error(`[mcp:${this.serverName}] ${text.slice(0, 240)}`);
    });

    proc.on("exit", () => {
      this.proc = null;
      for (const [, p] of this.pending) {
        clearTimeout(p.timer);
        p.reject(new Error(`MCP server ${this.serverName} exited`));
      }
      this.pending.clear();
    });

    await this.request("initialize", {
      protocolVersion: "2024-11-05",
      capabilities: {},
      clientInfo: { name: "r1-gateway", version: "0.6.0" },
    });
    this.notify("notifications/initialized", {});

    const listRes = (await this.request("tools/list", {})) as {
      tools?: Array<{ name: string; description?: string; inputSchema?: Record<string, unknown> }>;
    };
    const rawTools = listRes?.tools ?? [];
    this.tools = rawTools.map((t) => ({
      fullName: sanitizeName(`mcp__${this.serverName}__${t.name}`),
      serverName: this.serverName,
      toolName: t.name,
      description: (t.description || `MCP tool ${t.name} from ${this.serverName}`).slice(0, 300),
      inputSchema: sanitizeGeminiSchema(t.inputSchema ?? { type: "object", properties: {} }),
    }));
    console.log(`[mcp:${this.serverName}] connected (${this.tools.length} tools)`);
  }

  async callTool(toolName: string, args: Record<string, unknown>): Promise<unknown> {
    if (!this.proc) {
      await this.start();
    }
    return this.request("tools/call", { name: toolName, arguments: args }, 20_000);
  }

  stop(): void {
    if (this.proc) {
      try {
        this.proc.kill();
      } catch {}
      this.proc = null;
    }
  }

  private notify(method: string, params: Record<string, unknown>): void {
    if (!this.proc) return;
    this.proc.stdin.write(JSON.stringify({ jsonrpc: "2.0", method, params }) + "\n");
  }

  private request(method: string, params: Record<string, unknown>, timeoutMs = 12_000): Promise<unknown> {
    const proc = this.proc;
    if (!proc) return Promise.reject(new Error(`MCP server ${this.serverName} not running`));
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`MCP ${this.serverName}.${method} timed out`));
      }, timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
      proc.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });
  }
}

/**
 * Lightweight zero-dependency stdio MCP client registry loaded from gateway/mcp.json.
 */
export class McpManager {
  private clients = new Map<string, StdioMcpClient>();
  private toolIndex = new Map<string, { client: StdioMcpClient; def: McpToolDef }>();

  async loadFromFile(configPath: string): Promise<void> {
    if (!fs.existsSync(configPath)) return;
    let parsed: McpConfigFile;
    try {
      parsed = JSON.parse(fs.readFileSync(configPath, "utf8")) as McpConfigFile;
    } catch (err) {
      console.error("[mcp] failed parsing mcp.json:", (err as Error).message);
      return;
    }
    const servers = parsed.mcpServers ?? {};
    for (const [name, cfg] of Object.entries(servers)) {
      if (!cfg || cfg.disabled || !cfg.command) continue;
      const client = new StdioMcpClient(name, cfg);
      try {
        await client.start();
        this.clients.set(name, client);
        for (const def of client.tools) {
          this.toolIndex.set(def.fullName, { client, def });
        }
      } catch (err) {
        console.error(`[mcp:${name}] failed to start:`, (err as Error).message);
      }
    }
  }

  listTools(): McpToolDef[] {
    return Array.from(this.toolIndex.values()).map((v) => v.def);
  }

  hasTool(fullName: string): boolean {
    return this.toolIndex.has(fullName);
  }

  getServerName(fullName: string): string {
    return this.toolIndex.get(fullName)?.def.serverName ?? "mcp";
  }

  async callTool(fullName: string, args: Record<string, unknown>): Promise<unknown> {
    const hit = this.toolIndex.get(fullName);
    if (!hit) throw new Error(`Unknown MCP tool: ${fullName}`);
    return hit.client.callTool(hit.def.toolName, args);
  }

  stopAll(): void {
    for (const c of this.clients.values()) c.stop();
    this.clients.clear();
    this.toolIndex.clear();
  }
}

function sanitizeName(s: string): string {
  return s.replace(/[^A-Za-z0-9_]/g, "_").slice(0, 63);
}

/** Strip JSON Schema fields that Gemini functionDeclarations reject (e.g. $schema, additionalProperties). */
function sanitizeGeminiSchema(schema: Record<string, unknown>): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  const allowed = new Set(["type", "description", "enum", "properties", "required", "items"]);
  for (const [k, v] of Object.entries(schema)) {
    if (!allowed.has(k)) continue;
    if (k === "properties" && v && typeof v === "object" && !Array.isArray(v)) {
      const props: Record<string, unknown> = {};
      for (const [pk, pv] of Object.entries(v as Record<string, unknown>)) {
        if (pv && typeof pv === "object" && !Array.isArray(pv)) {
          props[pk] = sanitizeGeminiSchema(pv as Record<string, unknown>);
        }
      }
      out.properties = props;
    } else if (k === "items" && v && typeof v === "object" && !Array.isArray(v)) {
      out.items = sanitizeGeminiSchema(v as Record<string, unknown>);
    } else {
      out[k] = v;
    }
  }
  if (!out.type) out.type = "object";
  return out;
}
