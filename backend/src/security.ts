import { createHash, timingSafeEqual } from "node:crypto";
import { appendFile } from "node:fs/promises";
import type { NextFunction, Request, Response } from "express";

/** Bearer tokens are configured as SHA-256 hashes: TOOLBOX_TOKEN_HASHES="<hex>,<hex>". */
const tokenHashes = (process.env.TOOLBOX_TOKEN_HASHES ?? "").split(",").map((s) => s.trim().toLowerCase()).filter(Boolean);

export function sha256(s: string | Buffer): string {
  return createHash("sha256").update(s).digest("hex");
}

export interface AuthedRequest extends Request { userId?: string }

export function auth(req: AuthedRequest, res: Response, next: NextFunction): void {
  const header = req.header("authorization") ?? "";
  const token = header.startsWith("Bearer ") ? header.slice(7) : "";
  const h = Buffer.from(sha256(token));
  const ok = token.length > 0 && tokenHashes.some((t) => t.length === h.length && timingSafeEqual(Buffer.from(t), h));
  if (!ok) { res.status(401).json({ error: { message: "Invalid or missing token" } }); return; }
  req.userId = sha256(token).slice(0, 16); // stable pseudonymous id; the token itself is never logged
  next();
}

/** Fixed-window rate limiter per user and route group. */
export function rateLimit(group: string, perMinute: number) {
  const windows = new Map<string, { start: number; count: number }>();
  return (req: AuthedRequest, res: Response, next: NextFunction): void => {
    const key = `${group}:${req.userId ?? req.ip}`;
    const now = Date.now();
    const w = windows.get(key);
    if (!w || now - w.start > 60_000) windows.set(key, { start: now, count: 1 });
    else if (++w.count > perMinute) { res.status(429).json({ error: { message: "Rate limit exceeded" } }); return; }
    next();
  };
}

/** Append-only JSON-lines audit log (no request bodies, no secrets). */
export async function audit(event: string, userId: string | undefined, details: Record<string, unknown> = {}): Promise<void> {
  const line = JSON.stringify({ t: new Date().toISOString(), event, user: userId, ...details }) + "\n";
  await appendFile(process.env.AUDIT_LOG ?? "audit.log", line).catch(() => undefined);
}
