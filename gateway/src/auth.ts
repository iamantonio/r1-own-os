import crypto from "node:crypto";
import type http from "node:http";

/** Who may call an HTTP route: the R1 (device), the Mac bridge, or the owner's web UI (admin). */
export type Role = "admin" | "device" | "bridge";

/** Header only: a ?token= query string ends up in proxy and access logs. */
export function getBearer(req: http.IncomingMessage): string {
  const auth = req.headers.authorization || "";
  return auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
}

export function timingSafeEqualStr(a: string, b: string): boolean {
  const ab = Buffer.from(a, "utf8");
  const bb = Buffer.from(b, "utf8");
  if (ab.length !== bb.length) {
    crypto.timingSafeEqual(ab, ab); // keep timing roughly constant
    return false;
  }
  return crypto.timingSafeEqual(ab, bb);
}

/**
 * One place for route authorization, replacing the per-route token
 * comparisons. Tokens are read through a getter because the device token can
 * be rotated (revoke) while the gateway runs.
 */
export function makeAuth(tokens: () => Record<Role, string>) {
  return {
    /**
     * True if the request carries the token of one of `roles`. Each role is
     * compared directly, so two roles configured with the same token still work.
     */
    has(req: http.IncomingMessage, ...roles: Role[]): boolean {
      const tok = getBearer(req);
      if (!tok) return false;
      const t = tokens();
      return roles.some((role) => timingSafeEqualStr(tok, t[role]));
    },
  };
}
