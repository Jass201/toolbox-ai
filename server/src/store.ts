import { createHash, randomBytes, randomInt, timingSafeEqual } from "node:crypto";
import { mkdirSync, readFileSync, renameSync, writeFileSync, existsSync, rmSync } from "node:fs";
import { join } from "node:path";

export interface Device { id: string; groupId: string; name: string; platform: string; tokenHash: string; createdAt: number; lastSeen: number }
export interface Transfer {
  id: string; groupId: string; from: string; to: string[]; received: string[];
  size: number; meta: string; createdAt: number; expiresAt: number; complete: boolean;
}
export interface Pairing { id: string; codeHash: string; groupId: string | null; initiator: string | null; expiresAt: number; attempts: number; completedBy?: string }

interface State { groups: Record<string, { createdAt: number }>; devices: Record<string, Device>; transfers: Record<string, Transfer> }

export const sha256 = (s: string | Buffer) => createHash("sha256").update(s).digest("hex");
export const newId = () => randomBytes(12).toString("base64url");
export const newToken = () => randomBytes(32).toString("base64url");
export const newCode = () => String(randomInt(0, 1_000_000)).padStart(6, "0");

export function safeEqualHex(a: string, b: string): boolean {
  const x = Buffer.from(a, "hex"), y = Buffer.from(b, "hex");
  return x.length === y.length && timingSafeEqual(x, y);
}

/** Small JSON-file store with atomic writes. Personal/family scale; swap for a DB if you outgrow it. */
export class Store {
  private state: State = { groups: {}, devices: {}, transfers: {} };
  readonly pairings = new Map<string, Pairing>();
  private saveTimer: NodeJS.Timeout | null = null;
  readonly filesDir: string;
  private readonly file: string;

  constructor(readonly dataDir: string) {
    mkdirSync(dataDir, { recursive: true });
    this.filesDir = join(dataDir, "files");
    mkdirSync(this.filesDir, { recursive: true });
    this.file = join(dataDir, "state.json");
    if (existsSync(this.file)) this.state = JSON.parse(readFileSync(this.file, "utf8"));
  }

  save(): void {
    if (this.saveTimer) return;
    this.saveTimer = setTimeout(() => { this.saveTimer = null; this.flush(); }, 200);
  }

  flush(): void {
    if (this.saveTimer) { clearTimeout(this.saveTimer); this.saveTimer = null; }
    const tmp = this.file + ".tmp";
    writeFileSync(tmp, JSON.stringify(this.state));
    renameSync(tmp, this.file);
  }

  createGroup(): string { const id = newId(); this.state.groups[id] = { createdAt: Date.now() }; this.save(); return id; }

  addDevice(groupId: string, name: string, platform: string): { device: Device; token: string } {
    const token = newToken();
    const device: Device = { id: newId(), groupId, name: name.slice(0, 60) || "Device", platform: platform.slice(0, 20), tokenHash: sha256(token), createdAt: Date.now(), lastSeen: Date.now() };
    this.state.devices[device.id] = device; this.save();
    return { device, token };
  }

  deviceByToken(token: string): Device | undefined {
    if (!token) return undefined;
    const h = sha256(token);
    return Object.values(this.state.devices).find((d) => safeEqualHex(d.tokenHash, h));
  }

  device(id: string): Device | undefined { return this.state.devices[id]; }
  groupDevices(groupId: string): Device[] { return Object.values(this.state.devices).filter((d) => d.groupId === groupId); }

  removeDevice(id: string): void {
    const d = this.state.devices[id]; if (!d) return;
    delete this.state.devices[id];
    for (const t of Object.values(this.state.transfers)) {
      if (t.from === id) this.deleteTransfer(t.id);
      else if (t.to.includes(id)) { t.to = t.to.filter((x) => x !== id); if (t.to.every((x) => t.received.includes(x))) this.deleteTransfer(t.id); }
    }
    if (this.groupDevices(d.groupId).length === 0) delete this.state.groups[d.groupId];
    this.save();
  }

  touch(d: Device): void { d.lastSeen = Date.now(); this.save(); }

  addTransfer(t: Transfer): void { this.state.transfers[t.id] = t; this.save(); }
  transfer(id: string): Transfer | undefined { return this.state.transfers[id]; }
  transfersFor(deviceId: string): Transfer[] {
    return Object.values(this.state.transfers).filter((t) => t.complete && t.to.includes(deviceId) && !t.received.includes(deviceId)).sort((a, b) => a.createdAt - b.createdAt);
  }
  groupUsage(groupId: string): number { return Object.values(this.state.transfers).filter((t) => t.groupId === groupId).reduce((s, t) => s + t.size, 0); }
  transferPath(id: string): string { return join(this.filesDir, id); }

  deleteTransfer(id: string): void {
    delete this.state.transfers[id];
    rmSync(this.transferPath(id), { force: true });
    this.save();
  }

  expired(now = Date.now()): Transfer[] { return Object.values(this.state.transfers).filter((t) => t.expiresAt < now); }
  allTransfers(): Transfer[] { return Object.values(this.state.transfers); }
}
