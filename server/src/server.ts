import { createServer, type IncomingMessage, type ServerResponse, type Server } from "node:http";
import { createReadStream, createWriteStream, statSync } from "node:fs";
import { pipeline } from "node:stream/promises";
import { Transform } from "node:stream";
import { WebSocketServer, type WebSocket } from "ws";
import { Store, newCode, newId, sha256, safeEqualHex, type Device, type Transfer } from "./store.js";

export interface Config {
  dataDir: string;
  accessKey: string;          // required to create a new group (keeps strangers off your relay)
  maxFileBytes: number;
  groupQuotaBytes: number;
  ttlMs: number;
  requestsPerMinute: number;
}

class HttpError extends Error { constructor(readonly status: number, message: string) { super(message); } }

export function createRelay(cfg: Config): { server: Server; store: Store; close: () => Promise<void> } {
  const store = new Store(cfg.dataDir);
  const sockets = new Map<string, Set<WebSocket>>(); // deviceId -> sockets
  const rate = new Map<string, { start: number; n: number }>();

  const send = (res: ServerResponse, status: number, body?: unknown) => {
    res.writeHead(status, { "content-type": "application/json", "cache-control": "no-store" });
    res.end(body === undefined ? "" : JSON.stringify(body));
  };

  const readJson = async (req: IncomingMessage, limit = 16_384): Promise<Record<string, unknown>> => {
    let size = 0; const chunks: Buffer[] = [];
    for await (const c of req) { size += (c as Buffer).length; if (size > limit) throw new HttpError(413, "Body too large"); chunks.push(c as Buffer); }
    try { return chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {}; } catch { throw new HttpError(400, "Invalid JSON"); }
  };

  const bearer = (req: IncomingMessage, url: URL) => {
    const h = req.headers.authorization ?? "";
    return h.startsWith("Bearer ") ? h.slice(7) : (url.searchParams.get("token") ?? "");
  };

  const authed = (req: IncomingMessage, url: URL): Device => {
    const d = store.deviceByToken(bearer(req, url));
    if (!d) throw new HttpError(401, "Not paired or token revoked");
    const now = Date.now(); const r = rate.get(d.id);
    if (!r || now - r.start > 60_000) rate.set(d.id, { start: now, n: 1 });
    else if (++r.n > cfg.requestsPerMinute) throw new HttpError(429, "Too many requests");
    store.touch(d);
    return d;
  };

  const notify = (deviceIds: string[], event: unknown) => {
    const msg = JSON.stringify(event);
    for (const id of deviceIds) for (const ws of sockets.get(id) ?? []) if (ws.readyState === ws.OPEN) ws.send(msg);
  };
  const publicDevice = (d: Device) => ({ id: d.id, name: d.name, platform: d.platform, lastSeen: d.lastSeen, online: (sockets.get(d.id)?.size ?? 0) > 0 });
  const publicTransfer = (t: Transfer) => ({ id: t.id, from: t.from, to: t.to, size: t.size, meta: t.meta, createdAt: t.createdAt, expiresAt: t.expiresAt });
  const devicesChanged = (groupId: string) => notify(store.groupDevices(groupId).map((d) => d.id), { type: "devices" });

  async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const url = new URL(req.url ?? "/", "http://relay");
    const p = url.pathname; const m = req.method ?? "GET";

    if (p === "/healthz") return send(res, 200, { ok: true });

    // ---- Pairing ----
    if (m === "POST" && p === "/v1/pair/start") {
      const body = await readJson(req);
      const token = bearer(req, url);
      let groupId: string; let initiator: Device | undefined; let created: { device: Device; token: string } | undefined;
      if (token) {
        initiator = store.deviceByToken(token); if (!initiator) throw new HttpError(401, "Invalid token");
        groupId = initiator.groupId;
      } else {
        const key = String(req.headers["x-ferry-access"] ?? "");
        if (!cfg.accessKey || !key || !safeEqualHex(sha256(key), sha256(cfg.accessKey))) throw new HttpError(403, "Wrong server access key");
        groupId = store.createGroup();
        created = store.addDevice(groupId, String(body.deviceName ?? "Computer"), String(body.platform ?? "desktop"));
        initiator = created.device;
      }
      const code = newCode(); const id = newId();
      store.pairings.set(id, { id, codeHash: sha256(code), groupId, initiator: initiator.id, expiresAt: Date.now() + 10 * 60_000, attempts: 0 });
      return send(res, 201, { pairId: id, code, expiresAt: Date.now() + 10 * 60_000, device: created ? { id: created.device.id, token: created.token, groupId } : undefined });
    }
    if (m === "GET" && p.startsWith("/v1/pair/") && p.split("/").length === 4) {
      const me = authed(req, url);
      const pr = store.pairings.get(p.split("/")[3]);
      if (!pr || pr.groupId !== me.groupId) throw new HttpError(404, "Unknown pairing");
      return send(res, 200, { completed: !!pr.completedBy, expired: pr.expiresAt < Date.now(), device: pr.completedBy ? publicDevice(store.device(pr.completedBy)!) : undefined });
    }
    if (m === "POST" && p === "/v1/pair/complete") {
      const body = await readJson(req);
      const pr = store.pairings.get(String(body.pairId ?? ""));
      if (!pr || pr.expiresAt < Date.now() || pr.completedBy) throw new HttpError(410, "Pairing code expired — show a new QR code");
      if (++pr.attempts > 5) { store.pairings.delete(pr.id); throw new HttpError(429, "Too many attempts"); }
      if (!safeEqualHex(sha256(String(body.code ?? "")), pr.codeHash)) throw new HttpError(403, "Wrong pairing code");
      const { device, token } = store.addDevice(pr.groupId!, String(body.deviceName ?? "Phone"), String(body.platform ?? "android"));
      pr.completedBy = device.id;
      devicesChanged(device.groupId);
      return send(res, 201, { device: { id: device.id, token, groupId: device.groupId } });
    }

    // ---- Devices ----
    if (m === "GET" && p === "/v1/devices") {
      const me = authed(req, url);
      return send(res, 200, { me: me.id, devices: store.groupDevices(me.groupId).map(publicDevice) });
    }
    if (m === "PATCH" && p === "/v1/devices/me") {
      const me = authed(req, url); const body = await readJson(req);
      if (typeof body.name === "string" && body.name.trim()) { me.name = body.name.trim().slice(0, 60); store.save(); devicesChanged(me.groupId); }
      return send(res, 200, publicDevice(me));
    }
    if (m === "DELETE" && p.startsWith("/v1/devices/")) {
      const me = authed(req, url); const target = store.device(p.split("/")[3]);
      if (!target || target.groupId !== me.groupId) throw new HttpError(404, "Unknown device");
      const groupId = target.groupId; store.removeDevice(target.id);
      for (const ws of sockets.get(target.id) ?? []) ws.close(4001, "unpaired");
      devicesChanged(groupId);
      return send(res, 204);
    }

    // ---- Transfers ----
    if (m === "POST" && p === "/v1/transfers") {
      const me = authed(req, url);
      const meta = String(req.headers["x-ferry-meta"] ?? "");
      if (!meta || meta.length > 8192) throw new HttpError(400, "Missing or oversized X-Ferry-Meta");
      const toParam = url.searchParams.get("to") ?? "all";
      const peers = store.groupDevices(me.groupId).filter((d) => d.id !== me.id);
      const to = toParam === "all" ? peers.map((d) => d.id) : peers.filter((d) => d.id === toParam).map((d) => d.id);
      if (to.length === 0) throw new HttpError(400, "No paired device to send to");
      const declared = Number(req.headers["content-length"] ?? NaN);
      if (!Number.isNaN(declared) && declared > cfg.maxFileBytes) throw new HttpError(413, "File is larger than this relay allows");
      const quotaLeft = cfg.groupQuotaBytes - store.groupUsage(me.groupId);
      if (quotaLeft <= 0 || (!Number.isNaN(declared) && declared > quotaLeft)) throw new HttpError(507, "Relay storage for your devices is full — receive pending files first");

      const t: Transfer = { id: newId(), groupId: me.groupId, from: me.id, to, received: [], size: 0, meta, createdAt: Date.now(), expiresAt: Date.now() + cfg.ttlMs, complete: false };
      store.addTransfer(t);
      const limit = Math.min(cfg.maxFileBytes, quotaLeft);
      const counter = new Transform({ transform(chunk: Buffer, _e, cb) { t.size += chunk.length; if (t.size > limit) cb(new HttpError(413, "File is too large")); else cb(null, chunk); } });
      try {
        await pipeline(req, counter, createWriteStream(store.transferPath(t.id)));
      } catch (e) {
        store.deleteTransfer(t.id);
        throw e instanceof HttpError ? e : new HttpError(400, "Upload interrupted");
      }
      t.complete = true; store.save();
      notify(to, { type: "transfer", transfer: publicTransfer(t) });
      return send(res, 201, { transfer: publicTransfer(t) });
    }
    if (m === "GET" && p === "/v1/transfers") {
      const me = authed(req, url);
      return send(res, 200, { transfers: store.transfersFor(me.id).map(publicTransfer) });
    }
    if (m === "GET" && /^\/v1\/transfers\/[^/]+\/content$/.test(p)) {
      const me = authed(req, url); const t = store.transfer(p.split("/")[3]);
      if (!t || !t.complete || !t.to.includes(me.id)) throw new HttpError(404, "Transfer not found or already removed");
      res.writeHead(200, { "content-type": "application/octet-stream", "content-length": String(statSync(store.transferPath(t.id)).size) });
      await pipeline(createReadStream(store.transferPath(t.id)), res).catch(() => undefined);
      return;
    }
    if (m === "DELETE" && p.startsWith("/v1/transfers/")) {
      const me = authed(req, url); const t = store.transfer(p.split("/")[3]);
      if (!t || t.groupId !== me.groupId) throw new HttpError(404, "Transfer not found");
      if (t.from === me.id) { store.deleteTransfer(t.id); notify(t.to, { type: "transfer-removed", id: t.id }); }
      else if (t.to.includes(me.id)) {
        if (!t.received.includes(me.id)) t.received.push(me.id);
        if (t.to.every((x) => t.received.includes(x))) store.deleteTransfer(t.id); else store.save();
        notify([t.from], { type: "transfer-received", id: t.id, by: me.id });
      } else throw new HttpError(403, "Not your transfer");
      return send(res, 204);
    }

    throw new HttpError(404, "Not found");
  }

  const server = createServer((req, res) => {
    handle(req, res).catch((e: unknown) => {
      const status = e instanceof HttpError ? e.status : 500;
      if (status === 500) console.error(e);
      if (!res.headersSent) send(res, status, { error: e instanceof HttpError ? e.message : "Server error" });
      else res.destroy();
      req.resume();
    });
  });

  const wss = new WebSocketServer({ noServer: true });
  server.on("upgrade", (req, socket, head) => {
    const url = new URL(req.url ?? "/", "http://relay");
    const d = url.pathname === "/v1/ws" ? store.deviceByToken(bearer(req, url)) : undefined;
    if (!d) { socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n"); socket.destroy(); return; }
    wss.handleUpgrade(req, socket, head, (ws) => {
      const set = sockets.get(d.id) ?? new Set(); set.add(ws); sockets.set(d.id, set);
      const wasOffline = set.size === 1;
      store.touch(d);
      if (wasOffline) devicesChanged(d.groupId);
      ws.send(JSON.stringify({ type: "hello", device: publicDevice(d), pending: store.transfersFor(d.id).length }));
      let alive = true;
      ws.on("pong", () => { alive = true; store.touch(d); });
      const ping = setInterval(() => { if (!alive) { ws.terminate(); return; } alive = false; ws.ping(); }, 25_000);
      ws.on("close", () => { clearInterval(ping); set.delete(ws); if (set.size === 0) { sockets.delete(d.id); devicesChanged(d.groupId); } });
      ws.on("message", () => undefined);
    });
  });

  const janitor = setInterval(() => {
    for (const t of store.expired()) { store.deleteTransfer(t.id); notify([t.from, ...t.to], { type: "transfer-removed", id: t.id, reason: "expired" }); }
    for (const [id, pr] of store.pairings) if (pr.expiresAt < Date.now() - 60_000) store.pairings.delete(id);
  }, 60_000);
  janitor.unref();

  // Uploads interrupted by a crash/restart never completed: clean them up at start.
  for (const t of store.allTransfers()) if (!t.complete) store.deleteTransfer(t.id);

  return {
    server, store,
    close: () => new Promise<void>((resolve) => { clearInterval(janitor); for (const c of wss.clients) c.terminate(); store.flush(); server.close(() => resolve()); }),
  };
}
