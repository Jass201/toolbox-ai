import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { AddressInfo } from "node:net";
import WebSocket from "ws";
import { createRelay } from "../server.js";

const dir = mkdtempSync(join(tmpdir(), "ferry-"));
const relay = createRelay({ dataDir: dir, accessKey: "test-access-key", maxFileBytes: 1024 * 1024, groupQuotaBytes: 3 * 1024 * 1024, ttlMs: 60_000, requestsPerMinute: 1000 });
let base = "";

before(() => new Promise<void>((r) => relay.server.listen(0, "127.0.0.1", () => { base = `http://127.0.0.1:${(relay.server.address() as AddressInfo).port}`; r(); })));
after(async () => { await relay.close(); rmSync(dir, { recursive: true, force: true }); });

const j = async (path: string, init: RequestInit & { token?: string } = {}) => {
  const headers: Record<string, string> = { "content-type": "application/json", ...(init.headers as Record<string, string> ?? {}) };
  if (init.token) headers.authorization = `Bearer ${init.token}`;
  const r = await fetch(base + path, { ...init, headers });
  const text = await r.text();
  return { status: r.status, body: text ? JSON.parse(text) : undefined };
};

async function pairTwo() {
  const start = await j("/v1/pair/start", { method: "POST", headers: { "x-ferry-access": "test-access-key" }, body: JSON.stringify({ deviceName: "PC", platform: "windows" }) });
  assert.equal(start.status, 201);
  const done = await j("/v1/pair/complete", { method: "POST", body: JSON.stringify({ pairId: start.body.pairId, code: start.body.code, deviceName: "Phone", platform: "android" }) });
  assert.equal(done.status, 201);
  return { pc: start.body.device, phone: done.body.device, pairId: start.body.pairId };
}

test("rejects pairing without the access key", async () => {
  assert.equal((await j("/v1/pair/start", { method: "POST", headers: { "x-ferry-access": "nope" }, body: "{}" })).status, 403);
});

test("wrong code is rejected and attempts are limited", async () => {
  const s = await j("/v1/pair/start", { method: "POST", headers: { "x-ferry-access": "test-access-key" }, body: "{}" });
  const wrong = s.body.code === "000000" ? "111111" : "000000";
  for (let i = 0; i < 5; i++) assert.equal((await j("/v1/pair/complete", { method: "POST", body: JSON.stringify({ pairId: s.body.pairId, code: wrong }) })).status, 403);
  assert.equal((await j("/v1/pair/complete", { method: "POST", body: JSON.stringify({ pairId: s.body.pairId, code: s.body.code }) })).status, 429);
});

test("pair, list devices, poll pairing", async () => {
  const { pc, phone, pairId } = await pairTwo();
  assert.equal(pc.groupId, phone.groupId);
  const poll = await j(`/v1/pair/${pairId}`, { token: pc.token });
  assert.equal(poll.body.completed, true);
  const devs = await j("/v1/devices", { token: phone.token });
  assert.deepEqual(devs.body.devices.map((d: { name: string }) => d.name).sort(), ["PC", "Phone"]);
  assert.equal((await j("/v1/devices", { token: "bogus" })).status, 401);
});

test("upload, notify over websocket, download, acknowledge, delete", async () => {
  const { pc, phone } = await pairTwo();
  const ws = new WebSocket(base.replace("http", "ws") + "/v1/ws", { headers: { authorization: `Bearer ${pc.token}` } });
  const events: { type: string; transfer?: { id: string } }[] = [];
  await new Promise((r) => ws.on("open", r));
  ws.on("message", (m) => events.push(JSON.parse(String(m))));

  const payload = Buffer.from("FRY1 pretend-ciphertext ".repeat(1000));
  const up = await fetch(`${base}/v1/transfers?to=${pc.id}`, { method: "POST", headers: { authorization: `Bearer ${phone.token}`, "x-ferry-meta": "encrypted-meta" }, body: payload });
  assert.equal(up.status, 201);
  const { transfer } = await up.json() as { transfer: { id: string; size: number } };
  assert.equal(transfer.size, payload.length);

  await new Promise((r) => setTimeout(r, 100));
  assert.ok(events.some((e) => e.type === "transfer" && e.transfer?.id === transfer.id));

  const pending = await j("/v1/transfers", { token: pc.token });
  assert.equal(pending.body.transfers.length, 1);
  assert.equal(pending.body.transfers[0].meta, "encrypted-meta");
  // the sender can't download its own transfer
  assert.equal((await fetch(`${base}/v1/transfers/${transfer.id}/content`, { headers: { authorization: `Bearer ${phone.token}` } })).status, 404);

  const dl = await fetch(`${base}/v1/transfers/${transfer.id}/content`, { headers: { authorization: `Bearer ${pc.token}` } });
  assert.deepEqual(Buffer.from(await dl.arrayBuffer()), payload);
  assert.equal((await j(`/v1/transfers/${transfer.id}`, { method: "DELETE", token: pc.token })).status, 204);
  assert.equal((await j("/v1/transfers", { token: pc.token })).body.transfers.length, 0);
  assert.equal(relay.store.transfer(transfer.id), undefined);
  ws.close();
});

test("enforces max file size and quota", async () => {
  const { pc, phone } = await pairTwo();
  const big = Buffer.alloc(1024 * 1024 + 1);
  const r = await fetch(`${base}/v1/transfers?to=${pc.id}`, { method: "POST", headers: { authorization: `Bearer ${phone.token}`, "x-ferry-meta": "m" }, body: big });
  assert.equal(r.status, 413);
  const chunk = Buffer.alloc(900 * 1024);
  for (let i = 0; i < 3; i++) assert.equal((await fetch(`${base}/v1/transfers?to=${pc.id}`, { method: "POST", headers: { authorization: `Bearer ${phone.token}`, "x-ferry-meta": "m" }, body: chunk })).status, 201);
  assert.equal((await fetch(`${base}/v1/transfers?to=${pc.id}`, { method: "POST", headers: { authorization: `Bearer ${phone.token}`, "x-ferry-meta": "m" }, body: chunk })).status, 507);
});

test("unpairing revokes the token and removes its transfers", async () => {
  const { pc, phone } = await pairTwo();
  await fetch(`${base}/v1/transfers?to=${pc.id}`, { method: "POST", headers: { authorization: `Bearer ${phone.token}`, "x-ferry-meta": "m" }, body: Buffer.from("x") });
  assert.equal((await j(`/v1/devices/${phone.id}`, { method: "DELETE", token: pc.token })).status, 204);
  assert.equal((await j("/v1/devices", { token: phone.token })).status, 401);
  assert.equal((await j("/v1/transfers", { token: pc.token })).body.transfers.length, 0);
});
