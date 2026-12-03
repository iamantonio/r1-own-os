import type { ChildProcess } from "node:child_process";

/**
 * Child processes (Muse workers, MCP servers) emit "error" when they cannot be
 * spawned, and their pipes emit "error" (EPIPE) when written after the child
 * died. With no listener, Node throws and the whole gateway goes down. This
 * logs those instead. A failed spawn emits "error" but never "exit", so a
 * synthetic "exit" is emitted to let the caller's existing cleanup run.
 */
export function guardChild(proc: ChildProcess, label: string): void {
  proc.on("error", (err) => {
    console.error(`[${label}] process error: ${err.message}`);
    if (proc.pid === undefined && proc.exitCode === null) {
      proc.emit("exit", null, null);
    }
  });
  for (const stream of [proc.stdin, proc.stdout, proc.stderr]) {
    stream?.on("error", (err: Error) => {
      console.warn(`[${label}] stream error: ${err.message}`);
    });
  }
}
