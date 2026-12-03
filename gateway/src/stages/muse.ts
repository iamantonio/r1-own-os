import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import readline from "node:readline";

export interface MusePairCallbacks {
  onReady: (bleName: string) => void;
  onTx: (hex: string) => void;
  onDisconnect: (delay: number) => void;
  onPaired: (username: string, bleName: string) => void;
  onError: (err: string) => void;
}

export interface MuseRuntimeHooks {
  onCommandInvoke?: (name: string, params: Record<string, unknown>) => Promise<Record<string, unknown>>;
  onProactiveMessage?: (msg: { id: string; museName: string; reply: string }) => void;
}

/**
 * Manages Meta Muse pairing (`muse_pair_worker.py`) and live Noise/WebSocket chat (`muse_chat_worker.py`)
 * using Meta's official Apache-2.0 `musegadget` Python SDK.
 */
export class MuseBridgeManager {
  private readonly pythonBin: string;
  private readonly stateDir: string;
  private readonly stagesDir: string;
  private hooks: MuseRuntimeHooks = {};

  private pairProc: ChildProcessWithoutNullStreams | null = null;
  private chatProc: ChildProcessWithoutNullStreams | null = null;
  private pending = new Map<string, { resolve: (v: { reply: string; museName: string }) => void; reject: (e: Error) => void }>();

  connected = false;
  museName = "Muse";
  registeredSkills: string[] = [];

  constructor(opts: { pythonBin: string; stateDir: string; stagesDir: string }) {
    this.pythonBin = opts.pythonBin;
    this.stateDir = opts.stateDir;
    this.stagesDir = opts.stagesDir;
  }

  setRuntimeHooks(hooks: MuseRuntimeHooks): void {
    this.hooks = hooks;
  }

  isPaired(): boolean {
    return fs.existsSync(path.join(this.stateDir, "pairing.json"));
  }

  hasSdkToken(): boolean {
    return fs.existsSync(path.join(this.stateDir, "sdk_token"));
  }

  startChatWorker(): void {
    if (!fs.existsSync(this.pythonBin)) return;
    if (this.chatProc) return;
    const script = path.join(this.stagesDir, "muse_chat_worker.py");
    if (!fs.existsSync(script)) return;

    const proc = spawn(this.pythonBin, [script], {
      env: { ...process.env, MUSEGADGET_STATE_DIR: this.stateDir },
      stdio: ["pipe", "pipe", "pipe"],
    });
    this.chatProc = proc;

    const rl = readline.createInterface({ input: proc.stdout });
    rl.on("line", (line) => {
      try {
        const msg = JSON.parse(line) as Record<string, unknown>;
        if (msg.event === "status") {
          this.connected = Boolean(msg.connected);
          if (typeof msg.muse_name === "string" && msg.muse_name) this.museName = msg.muse_name;
          if (Array.isArray(msg.skills)) this.registeredSkills = msg.skills.map(String);
          return;
        }
        if (msg.event === "proactive") {
          this.hooks.onProactiveMessage?.({
            id: String(msg.id || crypto.randomBytes(4).toString("hex")),
            museName: String(msg.muse_name || this.museName),
            reply: String(msg.reply || ""),
          });
          return;
        }
        if (msg.event === "cmd_invoke") {
          const rpcId = String(msg.rpc_id || "");
          const name = String(msg.name || "");
          const params = (msg.params && typeof msg.params === "object" ? msg.params : {}) as Record<string, unknown>;
          void Promise.resolve(
            this.hooks.onCommandInvoke
              ? this.hooks.onCommandInvoke(name, params)
              : { ok: false, error: { code: "unsupported", message: "No handler configured" } }
          )
            .catch((err) => ({ ok: false, error: { code: "failed", message: (err as Error).message } }))
            .then((result) => {
              try {
                proc.stdin.write(JSON.stringify({ cmd: "cmd_result", rpc_id: rpcId, result }) + "\n");
              } catch {}
            });
          return;
        }
        const id = typeof msg.id === "string" ? msg.id : "";
        const p = id ? this.pending.get(id) : undefined;
        if (p) {
          this.pending.delete(id);
          if (msg.ok) {
            p.resolve({
              reply: String(msg.reply || ""),
              museName: String(msg.muse_name || this.museName),
            });
          } else {
            p.reject(new Error(String(msg.error || "Muse error")));
          }
        }
      } catch {}
    });

    proc.stderr.on("data", (d: Buffer) => {
      console.error(d.toString("utf8").trim());
    });

    proc.on("exit", () => {
      this.chatProc = null;
      this.connected = false;
      for (const [, p] of this.pending) p.reject(new Error("Muse worker restarted"));
      this.pending.clear();
      // Auto-restart after 3s if paired
      setTimeout(() => {
        if (this.isPaired()) this.startChatWorker();
      }, 3000);
    });
  }

  async askMuse(text: string, jpegImage?: Buffer): Promise<{ reply: string; museName: string }> {
    if (!this.isPaired()) throw new Error("Muse is not paired yet (open 05 SYS -> PAIR MUSE)");
    if (!this.chatProc) this.startChatWorker();
    const proc = this.chatProc;
    if (!proc) throw new Error("Muse Python runtime unavailable");

    const id = `m_${crypto.randomBytes(5).toString("hex")}`;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error("Muse reply timed out"));
      }, 50_000);
      this.pending.set(id, {
        resolve: (v) => { clearTimeout(timer); resolve(v); },
        reject: (e) => { clearTimeout(timer); reject(e); },
      });
      const payload: Record<string, unknown> = { id, text };
      if (jpegImage && jpegImage.length > 0) {
        payload.jpeg_b64 = jpegImage.toString("base64");
      }
      proc.stdin.write(JSON.stringify(payload) + "\n");
    });
  }

  // ---- On-demand BLE pairing bridge ----------------------------------------

  startPairing(cb: MusePairCallbacks): void {
    this.stopPairing();
    if (!fs.existsSync(this.pythonBin)) {
      cb.onError("muse_python_missing");
      return;
    }
    const script = path.join(this.stagesDir, "muse_pair_worker.py");
    const proc = spawn(this.pythonBin, [script], {
      env: { ...process.env, MUSEGADGET_STATE_DIR: this.stateDir },
      stdio: ["pipe", "pipe", "pipe"],
    });
    this.pairProc = proc;

    const rl = readline.createInterface({ input: proc.stdout });
    rl.on("line", (line) => {
      try {
        const msg = JSON.parse(line) as Record<string, unknown>;
        if (msg.event === "ready") cb.onReady(String(msg.ble_name || ""));
        else if (msg.event === "tx") cb.onTx(String(msg.hex || ""));
        else if (msg.event === "disconnect") cb.onDisconnect(Number(msg.delay || 0.3));
        else if (msg.event === "paired") {
          cb.onPaired(String(msg.username || ""), String(msg.ble_name || ""));
          // Immediately start live Muse chat worker!
          this.startChatWorker();
        } else if (msg.event === "error") {
          cb.onError(String(msg.error || "pairing_error"));
        }
      } catch {}
    });

    proc.stderr.on("data", (d: Buffer) => {
      console.error(d.toString("utf8").trim());
    });

    proc.on("exit", () => {
      if (this.pairProc === proc) this.pairProc = null;
    });
  }

  feedBleRx(hex: string): void {
    this.pairProc?.stdin.write(JSON.stringify({ cmd: "rx", hex }) + "\n");
  }

  feedBleMtu(mtu: number): void {
    this.pairProc?.stdin.write(JSON.stringify({ cmd: "mtu", mtu }) + "\n");
  }

  feedBleDisconnect(): void {
    this.pairProc?.stdin.write(JSON.stringify({ cmd: "disconnect" }) + "\n");
  }

  stopPairing(): void {
    if (this.pairProc) {
      try {
        this.pairProc.stdin.write(JSON.stringify({ cmd: "stop" }) + "\n");
      } catch {}
      try {
        this.pairProc.kill();
      } catch {}
      this.pairProc = null;
    }
  }
}
