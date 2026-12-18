import { createReadStream, createWriteStream, statSync } from "node:fs";
import { rename, rm } from "node:fs/promises";
import * as http from "node:http";
import * as https from "node:https";
import { Readable, Transform } from "node:stream";
import { pipeline } from "node:stream/promises";
import WebSocket from "ws";
import { DecryptStream, EncryptStream, encryptedSize, openMeta, sealMeta, type Meta } from "./crypto";

export interface DeviceInfo { id: string; name: string; platform: string; online: boolean; lastSeen: number }
export interface TransferInfo { id: string; from: string; to: string[]; size: number; meta: string; createdAt: number; expiresAt: number }
export interface Credentials { server: string; token: string; deviceId: string; groupKey: Buffer }
export type RelayEvent = { type: "transfer"; transfer: TransferInfo } | { type: "transfer-removed"; id: string } | { type: "transfer-received"; id: string; by: string } | { type: "devices" } | { type: "hello"; pending: number };

export class RelayError extends Error { constructor(readonly status: number, message: string) { super(message); } }

function requestRaw(method: string, url: string, headers: Record<string, string>, body?: Readable | Buffer): Promise<http.IncomingMessage> {
  const u = new URL(url);
  const mod = u.protocol === "https:" ? https : http;
  return new Promise((resolve, reject) => {
    const req = mod.request(u, { method, headers }, resolve);
    req.on("error", reject);
    if (body instanceof Readable) body.on("error", (e) => req.destroy(e)).pipe(req);
    else req.end(body);
  });
}

async function readBody(res: http.IncomingMessage): Promise<string> {
  const chunks: Buffer[] = [];
  for await (const c of res) chunks.push(c as Buffer);
  return Buffer.concat(chunks).toString("utf8");
}

export async function api<T>(server: string, method: string, path: string, opts: { token?: string; body?: unknown; headers?: Record<string, string> } = {}): Promise<T> {
  const headers: Record<string, string> = { "content-type": "application/json", ...(opts.headers ?? {}) };
  if (opts.token) headers.authorization = `Bearer ${opts.token}`;
  const res = await requestRaw(method, server.replace(/\/$/, "") + path, headers, opts.body === undefined ? undefined : Buffer.from(JSON.stringify(opts.body)));
  const text = await readBody(res);
  const status = res.statusCode ?? 0;
  if (status >= 400) {
    let msg = `Relay error ${status}`;
    try { msg = JSON.parse(text).error ?? msg; } catch { /* keep default */ }
    throw new RelayError(status, msg);
  }
  return (text ? JSON.parse(text) : undefined) as T;
}

/** Builds the pairing link shown as a QR code. The group key travels only inside the QR, never to the relay. */
export function pairingUri(server: string, pairId: string, code: string, groupKey: Buffer): string {
  return `ferry://pair?s=${encodeURIComponent(server)}&p=${encodeURIComponent(pairId)}&c=${code}&k=${groupKey.toString("base64url")}`;
}

export class RelayClient {
  private ws: WebSocket | null = null;
  private retry = 0;
  private stopped = false;
  constructor(private readonly creds: Credentials, private readonly onEvent: (e: RelayEvent) => void, private readonly onStatus: (online: boolean) => void = () => {}) {}

  get deviceId() { return this.creds.deviceId; }
  private get server() { return this.creds.server.replace(/\/$/, ""); }

  devices() { return api<{ me: string; devices: DeviceInfo[] }>(this.server, "GET", "/v1/devices", { token: this.creds.token }); }
  pending() { return api<{ transfers: TransferInfo[] }>(this.server, "GET", "/v1/transfers", { token: this.creds.token }).then((r) => r.transfers); }
  rename(name: string) { return api(this.server, "PATCH", "/v1/devices/me", { token: this.creds.token, body: { name } }); }
  unpair(id: string) { return api(this.server, "DELETE", `/v1/devices/${id}`, { token: this.creds.token }); }
  ack(id: string) { return api(this.server, "DELETE", `/v1/transfers/${id}`, { token: this.creds.token }); }
  startPairing() { return api<{ pairId: string; code: string; expiresAt: number }>(this.server, "POST", "/v1/pair/start", { token: this.creds.token, body: {} }); }
  pairingStatus(pairId: string) { return api<{ completed: boolean; expired: boolean; device?: DeviceInfo }>(this.server, "GET", `/v1/pair/${pairId}`, { token: this.creds.token }); }
  openMeta(t: TransferInfo): Meta { return openMeta(this.creds.groupKey, t.meta); }

  /** Encrypts and uploads a file path or an in-memory buffer (used for text). */
  async send(to: string, meta: Meta, input: string | Buffer, onProgress: (sent: number, total: number) => void = () => {}): Promise<TransferInfo> {
    const source: Readable = typeof input === "string" ? createReadStream(input) : Readable.from([input]);
    const plainSize = typeof input === "string" ? statSync(input).size : input.length;
    let sent = 0;
    const counter = new Transform({ transform(c: Buffer, _e, cb) { sent += c.length; onProgress(sent, plainSize); cb(null, c); } });
    const body = source.pipe(counter).pipe(new EncryptStream(this.creds.groupKey));
    const res = await requestRaw("POST", `${this.server}/v1/transfers?to=${encodeURIComponent(to)}`, {
      authorization: `Bearer ${this.creds.token}`, "x-ferry-meta": sealMeta(this.creds.groupKey, meta),
      "content-type": "application/octet-stream", "content-length": String(encryptedSize(plainSize)),
    }, body);
    const text = await readBody(res);
    if ((res.statusCode ?? 0) >= 400) { let msg = `Upload failed (${res.statusCode})`; try { msg = JSON.parse(text).error ?? msg; } catch { /* */ } throw new RelayError(res.statusCode ?? 0, msg); }
    return JSON.parse(text).transfer as TransferInfo;
  }

  /** Downloads + decrypts into targetPath (via a temp file, so partial downloads never look complete). */
  async receive(t: TransferInfo, targetPath: string, onProgress: (got: number, total: number) => void = () => {}): Promise<void> {
    const res = await requestRaw("GET", `${this.server}/v1/transfers/${t.id}/content`, { authorization: `Bearer ${this.creds.token}` });
    if ((res.statusCode ?? 0) >= 400) { await readBody(res); throw new RelayError(res.statusCode ?? 0, "Download failed"); }
    let got = 0;
    const counter = new Transform({ transform(c: Buffer, _e, cb) { got += c.length; onProgress(got, t.size); cb(null, c); } });
    const tmp = targetPath + ".ferrypart";
    try {
      await pipeline(res, counter, new DecryptStream(this.creds.groupKey), createWriteStream(tmp));
      await rename(tmp, targetPath);
    } catch (e) { await rm(tmp, { force: true }); throw e; }
  }

  /** Reads an encrypted text transfer into memory. */
  async receiveText(t: TransferInfo): Promise<string> {
    const res = await requestRaw("GET", `${this.server}/v1/transfers/${t.id}/content`, { authorization: `Bearer ${this.creds.token}` });
    const chunks: Buffer[] = [];
    await pipeline(res, new DecryptStream(this.creds.groupKey), new Transform({ transform(c: Buffer, _e, cb) { chunks.push(c); cb(); } }));
    return Buffer.concat(chunks).toString("utf8");
  }

  connect(): void {
    this.stopped = false;
    const url = this.server.replace(/^http/, "ws") + "/v1/ws";
    const ws = new WebSocket(url, { headers: { authorization: `Bearer ${this.creds.token}` } });
    this.ws = ws;
    ws.on("open", () => { this.retry = 0; this.onStatus(true); });
    ws.on("message", (m) => { try { this.onEvent(JSON.parse(String(m)) as RelayEvent); } catch { /* ignore */ } });
    ws.on("close", (code) => {
      this.onStatus(false);
      if (this.stopped || code === 4001) return;
      const delay = Math.min(30_000, 1000 * 2 ** this.retry++);
      setTimeout(() => { if (!this.stopped) this.connect(); }, delay);
    });
    ws.on("error", () => undefined);
  }

  disconnect(): void { this.stopped = true; this.ws?.close(); this.ws = null; }
}
