import os from "node:os";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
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

const BRIDGE_ROOT = path.resolve(import.meta.dirname, "..");
loadEnvFile(path.join(BRIDGE_ROOT, ".env"));

const GATEWAY_WS_URL = process.env.GATEWAY_WS_URL || "ws://127.0.0.1:8787/ws/bridge";
const BRIDGE_TOKEN = process.env.BRIDGE_TOKEN || "r1-dev-bridge-token-change-me";
const AGENT_CMD = (process.env.AGENT_CMD || "").trim();
const WORKDIR = process.env.WORKDIR || process.cwd();

const RISKY_RE = /\b(delete|rm|remove|push|deploy|publish|send|email|merge|drop|reset|flash|wipe)\b/i;

let ws: WebSocket | null = null;
const activeJobs = new Set<string>();
const pendingApprovals = new Map<string, (approved: boolean) => void>();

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

async function runAgentJob(job: AgentJob): Promise<void> {
  if (activeJobs.has(job.job_id)) return;
  activeJobs.add(job.job_id);
  try {
    send({
      type: "job_progress",
      job_id: job.job_id,
      status: "running",
      summary: `Accepted on ${os.hostname()}`,
    });

    if (RISKY_RE.test(job.prompt)) {
      const approved = await requestApproval(
        job.job_id,
        "Run high-impact task",
        `Prompt flagged for approval:\n"${job.prompt}"`
      );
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
        summary: "PIN approved on R1; executing…",
      });
    }

    let output: string;
    if (AGENT_CMD) {
      output = await runConfiguredCli(job.job_id, AGENT_CMD, job.prompt);
    } else {
      // Built-in safe local worker when no external CLI is configured yet
      output = [
        `Executed on Mac (${os.hostname()}) in ${WORKDIR}`,
        `Task: ${job.prompt}`,
        `Time: ${new Date().toISOString()}`,
        "Configure AGENT_CMD in mac-bridge/.env (e.g. `claude -p`) to delegate to your preferred CLI agent.",
      ].join("\n");
    }

    send({
      type: "job_complete",
      job_id: job.job_id,
      status: "done",
      result: output,
    });
  } catch (err) {
    send({
      type: "job_complete",
      job_id: job.job_id,
      status: "failed",
      result: `Error: ${(err as Error).message}`,
    });
  } finally {
    activeJobs.delete(job.job_id);
  }
}

function runConfiguredCli(jobId: string, cmdLine: string, prompt: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const parts = cmdLine.split(/\s+/).filter(Boolean);
    const bin = parts[0];
    const args = [...parts.slice(1), prompt];
    const child = spawn(bin, args, { cwd: WORKDIR, stdio: ["ignore", "pipe", "pipe"] });
    let stdout = "";
    let stderr = "";
    let lastEmit = 0;

    child.stdout.on("data", (d: Buffer) => {
      stdout += d.toString("utf8");
      const now = Date.now();
      if (now - lastEmit > 1500) {
        lastEmit = now;
        send({
          type: "job_progress",
          job_id: jobId,
          status: "running",
          summary: "Running on Mac…",
          log_tail: stdout.slice(-240),
        });
      }
    });
    child.stderr.on("data", (d: Buffer) => {
      stderr += d.toString("utf8");
    });
    child.on("error", reject);
    child.on("close", (code) => {
      if (code === 0) resolve(stdout.trim() || "(completed with empty output)");
      else reject(new Error(`exit ${code}: ${(stderr || stdout).slice(-300)}`));
    });
  });
}

let backoffMs = 1000;

function connect(): void {
  const socket = new WebSocket(GATEWAY_WS_URL, {
    headers: { Authorization: `Bearer ${BRIDGE_TOKEN}` },
  });
  ws = socket;

  let hb: ReturnType<typeof setInterval> | null = null;

  socket.on("open", () => {
    backoffMs = 1000;
    console.log(`[mac-bridge] connected to ${GATEWAY_WS_URL}`);
    send({
      type: "bridge_hello",
      hostname: os.hostname(),
      capabilities: AGENT_CMD ? ["cli", AGENT_CMD.split(/\s+/)[0]] : ["local-worker"],
    });
    hb = setInterval(() => {
      send({ type: "bridge_heartbeat", active_jobs: Array.from(activeJobs) });
    }, 20_000);
  });

  socket.on("message", (raw) => {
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
    } else if (msg.type === "job_approval_decision") {
      const fn = pendingApprovals.get(msg.approval_id);
      if (fn) {
        pendingApprovals.delete(msg.approval_id);
        fn(msg.approved);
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

connect();
