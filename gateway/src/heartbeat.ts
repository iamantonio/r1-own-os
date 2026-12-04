import type { WebSocket } from "ws";

export const HEARTBEAT_MS = 20_000;

/**
 * Ping every `intervalMs` and terminate a socket that answered neither the
 * last ping nor sent anything since. A half-open socket otherwise still reads
 * OPEN, so the device or bridge looks online while everything sent to it is
 * lost. terminate() fires the socket's normal "close" handlers.
 */
export function startHeartbeat(ws: WebSocket, label: string, intervalMs = HEARTBEAT_MS): void {
  let alive = true;
  const markAlive = () => {
    alive = true;
  };
  ws.on("pong", markAlive);
  ws.on("message", markAlive);
  const timer = setInterval(() => {
    if (!alive) {
      console.warn(`[gateway] ${label} missed heartbeat; dropping connection`);
      ws.terminate();
      return;
    }
    alive = false;
    try {
      ws.ping();
    } catch {}
  }, intervalMs);
  timer.unref();
  ws.on("close", () => clearInterval(timer));
}
