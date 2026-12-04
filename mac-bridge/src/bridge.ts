import http from "node:http";
import os from "node:os";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFile, spawn, type ChildProcess } from "node:child_process";
import WebSocket from "ws";
import type {
  AgentJob,
  BridgeToGatewayMsg,
  GatewayToBridgeMsg,
} from "../../shared/protocol.js";

function loadEnvFile(envPath: string): void {
  if (!fs.existsSync(envPath)) return;
  for (const raw of fs.readFileSync(envPath, "utf8").split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    const eq = line.indexOf("=");
    if (eq <= 0) continue;
    const k = line.slice(0, eq).trim();
    const v = line.slice(eq + 1).trim().replace(/^["']|["']$/g, "");
    if (!(k in process.env) || process.env[k] === "") process.env[k] = v;
  }
}

interface WorkspaceDef {
  path: string;
  description?: string;
}

interface WorkerDef {
  cmd?: string;
  builtin?: "mac-control";
}

interface WorkspacesConfig {
  defaultWorkspace?: string;
  workspaces?: Record<string, WorkspaceDef>;
  workers?: Record<string, WorkerDef>;
  allowedShortcuts?: string[];
}

const BRIDGE_ROOT = path.resolve(import.meta.dirname, "..");
loadEnvFile(path.join(BRIDGE_ROOT, ".env"));

const GATEWAY_WS_URL = process.env.GATEWAY_WS_URL || "ws://127.0.0.1:8787/ws/bridge";
const BRIDGE_TOKEN = process.env.BRIDGE_TOKEN || "r1-dev-bridge-token-change-me";
const AGENT_CMD = (process.env.AGENT_CMD || "").trim();
const WORKDIR = process.env.WORKDIR || process.cwd();
const HOOK_PORT = Number(process.env.BRIDGE_HOOK_PORT ?? 17772);
const HOOK_SECRET = crypto.randomBytes(24).toString("hex");

function expandHome(p: string): string {
  if (p.startsWith("~/")) return path.join(os.homedir(), p.slice(2));
  return path.resolve(BRIDGE_ROOT, p);
}

function loadWorkspacesConfig(): WorkspacesConfig {
  // R1_WORKSPACES_FILE lets tests run the bridge without the real worker
  // config (which may launch unrestricted agents).
  const cfgPath = process.env.R1_WORKSPACES_FILE
    ? path.resolve(process.env.R1_WORKSPACES_FILE)
    : path.join(BRIDGE_ROOT, "workspaces.json");
  if (!fs.existsSync(cfgPath)) {
    return {
      defaultWorkspace: "default",
      workspaces: { default: { path: WORKDIR } },
      workers: {
        default: { cmd: AGENT_CMD },
        "mac-control": { builtin: "mac-control" },
      },
      allowedShortcuts: [],
    };
  }
  try {
    const parsed = JSON.parse(fs.readFileSync(cfgPath, "utf8")) as WorkspacesConfig;
    const workspaces = parsed.workspaces ?? { default: { path: WORKDIR } };
    const workers: Record<string, WorkerDef> = {
      default: { cmd: AGENT_CMD },
      "mac-control": { builtin: "mac-control" },
      ...(parsed.workers ?? {}),
    };
    return {
      defaultWorkspace: parsed.defaultWorkspace || Object.keys(workspaces)[0] || "default",
      workspaces,
      workers,
      allowedShortcuts: parsed.allowedShortcuts ?? [],
    };
  } catch (err) {
    console.error("[mac-bridge] failed to parse workspaces.json:", (err as Error).message);
    return {
      defaultWorkspace: "default",
      workspaces: { default: { path: WORKDIR } },
      workers: { default: { cmd: AGENT_CMD }, "mac-control": { builtin: "mac-control" } },
      allowedShortcuts: [],
    };
  }
}

const wsCfg = loadWorkspacesConfig();
const RISKY_RE = /\b(delete|rm|remove|push|deploy|publish|send|email|merge|drop|reset|flash|wipe)\b/i;

let ws: WebSocket | null = null;
const activeJobs = new Set<string>();
const activeChildren = new Map<string, ChildProcess>();
const cancelledJobs = new Set<string>();
const pendingApprovals = new Map<string, (approved: boolean) => void>();
const pendingQuestions = new Map<string, (answer: string) => void>();

function send(msg: BridgeToGatewayMsg): void {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(msg));
  }
}

function requestApproval(jobId: string, action: string, detail: string): Promise<boolean> {
  const approvalId = `apr_${crypto.randomBytes(4).toString("hex")}`;
  return new Promise<boolean>((resolve) => {
    pendingApprovals.set(approvalId, resolve);
    send({
      type: "job_request_approval",
      job_id: jobId,
      approval_id: approvalId,
      action,
      detail,
    });
  });
}

function askUserQuestion(jobId: string, prompt: string, options?: string[]): Promise<string> {
  const questionId = `q_${crypto.randomBytes(4).toString("hex")}`;
  return new Promise<string>((resolve) => {
    pendingQuestions.set(questionId, resolve);
    send({
      type: "job_question",
      job_id: jobId,
      question_id: questionId,
      prompt,
      options,
    });
  });
}

function resolveWorkspaceDir(job: AgentJob): { name: string; dir: string } {
  const map = wsCfg.workspaces ?? {};
  const explicit = (job.workspace || "").trim();
  if (explicit && map[explicit]) {
    return { name: explicit, dir: expandHome(map[explicit].path) };
  }
  // Auto-detect named workspace mentioned in prompt
  const low = job.prompt.toLowerCase();
  for (const [name, def] of Object.entries(map)) {
    if (name !== "default" && low.includes(name.toLowerCase())) {
      return { name, dir: expandHome(def.path) };
    }
  }
  const defName = wsCfg.defaultWorkspace || "default";
  const defPath = map[defName]?.path ?? WORKDIR;
  return { name: defName, dir: expandHome(defPath) };
}

function resolveWorker(job: AgentJob): { name: string; def: WorkerDef } {
  const map = wsCfg.workers ?? {};
  const explicit = (job.worker || "default").trim();
  if (map[explicit]) return { name: explicit, def: map[explicit] };
  // The model may say "Antigravity" or "antigravity-cli" for the "antigravity" worker.
  const norm = (s: string) => s.toLowerCase().replace(/[\s_-]+/g, "").replace(/cli$/, "");
  const match = Object.keys(map).find((k) => norm(k) === norm(explicit));
  if (match) return { name: match, def: map[match] };
  if (explicit !== "default") {
    console.warn(`[mac-bridge] unknown worker "${explicit}"; using default`);
  }
  // Auto-route obvious safe macOS desk commands to builtin mac-control
  if (/\b(clipboard|pbcopy|pbpaste|play music|pause music|next track|dev ports|listening ports|shortcut)\b/i.test(job.prompt)) {
    return { name: "mac-control", def: { builtin: "mac-control" } };
  }
  return { name: "default", def: map.default ?? { cmd: AGENT_CMD } };
}

function runExecFile(bin: string, args: string[], input?: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const child = execFile(bin, args, { timeout: 10_000 }, (err, stdout, stderr) => {
      if (err) reject(new Error(stderr.trim() || err.message));
      else resolve(stdout.trim());
    });
    if (input !== undefined && child.stdin) {
      child.stdin.write(input);
      child.stdin.end();
    }
  });
}

async function runMacControl(prompt: string): Promise<string> {
  const low = prompt.toLowerCase();
  if (os.platform() !== "darwin") {
    return `mac-control is only available on macOS (current host: ${os.platform()}).`;
  }
  if (/\b(read|get|what'?s in|show)\b.*\bclipboard\b/.test(low)) {
    const text = await runExecFile("pbpaste", []);
    return text ? `Mac clipboard:\n${text.slice(0, 600)}` : "Mac clipboard is empty.";
  }
  const copyMatch = prompt.match(/(?:copy|clipboard)\s*[:\-]?\s*["']?(.+?)["']?$/i);
  if (/\bcopy\b/.test(low) && copyMatch) {
    await runExecFile("pbcopy", [], copyMatch[1].trim());
    return `Copied to Mac clipboard: "${copyMatch[1].trim().slice(0, 120)}"`;
  }
  if (/\b(pause|play|toggle)\b.*\b(music|spotify|media)\b/.test(low)) {
    await runExecFile("osascript", ["-e", 'tell application "Music" to playpause']);
    return "Toggled macOS Music playback.";
  }
  if (/\b(next track|skip song)\b/.test(low)) {
    await runExecFile("osascript", ["-e", 'tell application "Music" to next track']);
    return "Skipped to next track.";
  }
  if (/\b(dev ports|listening ports|running servers)\b/.test(low)) {
    const out = await runExecFile("lsof", ["-nP", "-iTCP", "-sTCP:LISTEN"]);
    const lines = out.split(/\r?\n/).slice(0, 14).join("\n");
    return lines || "No listening TCP ports found.";
  }
  const scMatch = prompt.match(/shortcut\s+["']?([A-Za-z0-9 _-]+)["']?/i);
  if (scMatch) {
    const name = scMatch[1].trim();
    const allowed = wsCfg.allowedShortcuts ?? [];
    if (!allowed.includes(name)) {
      return `Shortcut "${name}" is not in mac-bridge/workspaces.json allowedShortcuts.`;
    }
    const out = await runExecFile("shortcuts", ["run", name]);
    return out || `Ran Apple Shortcut "${name}".`;
  }
  return "Supported mac-control tasks: read/copy clipboard, pause/play/next music, check listening dev ports, or run an allowed Apple Shortcut.";
}

async function runAgentJob(job: AgentJob): Promise<void> {
  if (activeJobs.has(job.job_id)) return;
  activeJobs.add(job.job_id);
  cancelledJobs.delete(job.job_id);
  try {
    const { name: wsName, dir: wsDir } = resolveWorkspaceDir(job);
    const { name: workerName, def: workerDef } = resolveWorker(job);

    send({
      type: "job_progress",
      job_id: job.job_id,
      status: "running",
      summary: `Running [${workerName}@${wsName}] on ${os.hostname()}`,
    });

    if (workerDef.builtin !== "mac-control" && RISKY_RE.test(job.prompt)) {
      const approved = await requestApproval(
        job.job_id,
        `Run high-impact task (${wsName})`,
        `Worker: ${workerName}\nWorkspace: ${wsDir}\nPrompt: "${job.prompt}"`
      );
      if (cancelledJobs.has(job.job_id)) return;
      if (!approved) {
        send({
          type: "job_complete",
          job_id: job.job_id,
          status: "failed",
          result: "Cancelled: rejected from R1 approval gate.",
        });
        return;
      }
      send({
        type: "job_progress",
        job_id: job.job_id,
        status: "running",
        summary: `PIN approved; executing [${workerName}@${wsName}]…`,
      });
    }

    let output: string;
    if (workerDef.builtin === "mac-control") {
      output = await runMacControl(job.prompt);
    } else if (workerDef.cmd && workerDef.cmd.trim()) {
      output = await runConfiguredCli(job.job_id, workerDef.cmd.trim(), job.prompt, wsDir);
    } else {
      output = [
        `Executed on Mac (${os.hostname()}) in ${wsDir} [workspace=${wsName}, worker=${workerName}]`,
        `Task: ${job.prompt}`,
        `Time: ${new Date().toISOString()}`,
        "Configure AGENT_CMD in mac-bridge/.env or workers in mac-bridge/workspaces.json to delegate to Claude Code / Codex / custom CLIs.",
      ].join("\n");
    }

    if (cancelledJobs.has(job.job_id)) return;
    send({
      type: "job_complete",
      job_id: job.job_id,
      status: "done",
      result: output,
    });
  } catch (err) {
    if (cancelledJobs.has(job.job_id)) return;
    send({
      type: "job_complete",
      job_id: job.job_id,
      status: "failed",
      result: `Error: ${(err as Error).message}`,
    });
  } finally {
    activeChildren.delete(job.job_id);
    activeJobs.delete(job.job_id);
  }
}

/** The bridge's own secrets never reach an agent process. */
const BRIDGE_SECRET_KEYS = new Set([
  "BRIDGE_TOKEN",
  "DEVICE_TOKEN",
  "ADMIN_TOKEN",
  "APPROVAL_PIN",
  "GATEWAY_WS_URL",
  "R1_BRIDGE_HOOK_SECRET",
]);

function agentEnv(jobId: string): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined && !BRIDGE_SECRET_KEYS.has(key)) env[key] = value;
  }
  env.R1_JOB_ID = jobId;
  return env;
}

/**
 * The prompt is one argv entry (no shell), but a prompt that starts with "-"
 * would still be parsed as a flag by the agent CLI (e.g. a permissions bypass).
 * A leading space keeps it positional for any argument parser.
 */
export function promptAsArg(prompt: string): string {
  return /^\s*-/.test(prompt) ? ` ${prompt.trimStart()}` : prompt;
}

function runConfiguredCli(jobId: string, cmdLine: string, prompt: string, cwd: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const parts = cmdLine.split(/\s+/).filter(Boolean);
    const bin = parts[0];
    const args = [...parts.slice(1), promptAsArg(prompt)];
    const env = agentEnv(jobId);
    if (HOOK_PORT > 0) {
      env.R1_BRIDGE_HOOK_URL = `http://127.0.0.1:${HOOK_PORT}`;
      env.R1_BRIDGE_HOOK_SECRET = HOOK_SECRET;
    }

    const child = spawn(bin, args, { cwd, env, stdio: ["ignore", "pipe", "pipe"] });
    activeChildren.set(jobId, child);
    let stdout = "";
    let stderr = "";
    let lastEmit = 0;

    child.stdout?.on("data", (d: Buffer) => {
      stdout += d.toString("utf8");
      const now = Date.now();
      if (now - lastEmit > 1500) {
        lastEmit = now;
        send({
          type: "job_progress",
          job_id: jobId,
          status: "running",
          summary: "Running on Mac…",
          log_tail: stdout.slice(-360),
        });
      }
    });
    child.stderr?.on("data", (d: Buffer) => {
      stderr += d.toString("utf8");
    });
    child.on("error", reject);
    child.on("close", (code) => {
      activeChildren.delete(jobId);
      if (cancelledJobs.has(jobId)) {
        resolve("Cancelled from R1.");
        return;
      }
      if (code === 0) resolve(stdout.trim() || "(completed with empty output)");
      else reject(new Error(`exit ${code}: ${(stderr || stdout).slice(-400)}`));
    });
  });
}

function cancelJob(jobId: string): void {
  cancelledJobs.add(jobId);
  const child = activeChildren.get(jobId);
  if (child) {
    try {
      child.kill("SIGTERM");
      setTimeout(() => {
        try {
          if (!child.killed) child.kill("SIGKILL");
        } catch {}
      }, 2000).unref();
    } catch {}
  }
  send({
    type: "job_complete",
    job_id: jobId,
    status: "failed",
    result: "Cancelled by user.",
  });
}

// ---- Optional Loopback Pre-Tool Approval & Clarifying Q&A Hook Server ------

function startLocalHookServer(): void {
  if (HOOK_PORT <= 0) return;
  const hookSrv = http.createServer(async (req, res) => {
    if (req.headers["x-bridge-hook-secret"] !== HOOK_SECRET) {
      res.writeHead(401, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "unauthorized" }));
      return;
    }
    const chunks: Buffer[] = [];
    for await (const c of req) chunks.push(Buffer.isBuffer(c) ? c : Buffer.from(c));
    let body: Record<string, unknown> = {};
    try {
      body = JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown>;
    } catch {}

    const jobId = String(body.job_id || "");
    if (!jobId) {
      res.writeHead(400, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: false, error: "missing_job_id" }));
      return;
    }

    if (req.method === "POST" && req.url === "/hook/approve") {
      const approved = await requestApproval(
        jobId,
        String(body.action || "Tool approval"),
        String(body.detail || "")
      );
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, approved }));
      return;
    }

    if (req.method === "POST" && req.url === "/hook/ask") {
      const options = Array.isArray(body.options) ? body.options.map(String) : undefined;
      const answer = await askUserQuestion(jobId, String(body.prompt || "Question"), options);
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, answer }));
      return;
    }

    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ ok: false, error: "not_found" }));
  });
  hookSrv.on("error", (err) => {
    console.warn(`[mac-bridge] local hook server disabled (${err.message})`);
  });
  hookSrv.listen(HOOK_PORT, "127.0.0.1", () => {
    console.log(`[mac-bridge] pre-tool hook server listening on 127.0.0.1:${HOOK_PORT}`);
  });
}

let backoffMs = 1000;

function connect(): void {
  const socket = new WebSocket(GATEWAY_WS_URL, {
    headers: { Authorization: `Bearer ${BRIDGE_TOKEN}` },
  });
  ws = socket;

  let hb: ReturnType<typeof setInterval> | null = null;
  // Anything from the gateway (message, ping, or the pong to our ping) proves
  // the link is alive. After 60 s of silence the socket is half-open: drop it
  // so the normal reconnect runs instead of sitting "connected" forever.
  let lastSeen = Date.now();
  const markSeen = () => {
    lastSeen = Date.now();
  };
  socket.on("ping", markSeen);
  socket.on("pong", markSeen);

  socket.on("open", () => {
    backoffMs = 1000;
    const workspaces = Object.keys(wsCfg.workspaces ?? { default: {} });
    const workers = Object.keys(wsCfg.workers ?? { default: {} });
    console.log(`[mac-bridge] connected to ${GATEWAY_WS_URL} (workspaces=${workspaces.join(",")}, workers=${workers.join(",")})`);
    send({
      type: "bridge_hello",
      hostname: os.hostname(),
      capabilities: AGENT_CMD ? ["cli", AGENT_CMD.split(/\s+/)[0], ...workers] : ["local-worker", ...workers],
      workspaces,
      workers,
    });
    markSeen();
    hb = setInterval(() => {
      if (Date.now() - lastSeen > 60_000) {
        console.warn("[mac-bridge] gateway silent for 60 s; reconnecting");
        socket.terminate();
        return;
      }
      try {
        socket.ping();
      } catch {}
      send({ type: "bridge_heartbeat", active_jobs: Array.from(activeJobs) });
    }, 20_000);
  });

  socket.on("message", (raw) => {
    markSeen();
    let msg: GatewayToBridgeMsg;
    try {
      msg = JSON.parse(raw.toString("utf8")) as GatewayToBridgeMsg;
    } catch {
      return;
    }
    if (msg.type === "bridge_welcome") {
      console.log(`[mac-bridge] welcome (queued=${msg.queued_count})`);
    } else if (msg.type === "job_dispatch") {
      console.log(`[mac-bridge] dispatching ${msg.job.job_id}: ${msg.job.prompt}`);
      void runAgentJob(msg.job);
    } else if (msg.type === "job_cancel") {
      console.log(`[mac-bridge] cancelling ${msg.job_id}`);
      cancelJob(msg.job_id);
    } else if (msg.type === "job_approval_decision") {
      const fn = pendingApprovals.get(msg.approval_id);
      if (fn) {
        pendingApprovals.delete(msg.approval_id);
        fn(msg.approved);
      }
    } else if (msg.type === "job_question_answer") {
      const fn = pendingQuestions.get(msg.question_id);
      if (fn) {
        pendingQuestions.delete(msg.question_id);
        fn(msg.answer);
      }
    }
  });

  socket.on("close", () => {
    if (hb) clearInterval(hb);
    if (ws === socket) ws = null;
    console.log(`[mac-bridge] disconnected; reconnecting in ${backoffMs}ms`);
    setTimeout(connect, backoffMs);
    backoffMs = Math.min(backoffMs * 2, 15_000);
  });

  socket.on("error", (err) => {
    console.error("[mac-bridge] socket error:", err.message);
  });
}

startLocalHookServer();
connect();
