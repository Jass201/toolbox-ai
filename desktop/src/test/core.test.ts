import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, writeFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { randomBytes } from "node:crypto";
import { Readable, Writable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { CHUNK, DecryptStream, EncryptStream, encryptedSize, openMeta, sealMeta, type Meta } from "../core/crypto";
import { RelayClient, api, type RelayEvent } from "../core/client";

async function run(input: Buffer, ...streams: NodeJS.ReadWriteStream[]): Promise<Buffer> {
  const out: Buffer[] = [];
  // feed in odd-sized pieces to exercise buffering
  const pieces: Buffer[] = []; for (let i = 0; i < input.length; i += 77_777) pieces.push(input.subarray(i, i + 77_777));
  await pipeline(Readable.from(pieces.length ? pieces : [Buffer.alloc(0)]), ...(streams as [NodeJS.ReadWriteStream]), new Writable({ write(c, _e, cb) { out.push(c); cb(); } }));
  return Buffer.concat(out);
}

const key = randomBytes(32);

for (const size of [0, 1, CHUNK - 1, CHUNK, CHUNK + 1, 3 * CHUNK + 12345]) {
  test(`round-trips ${size} bytes and size formula matches`, async () => {
    const plain = randomBytes(size);
    const enc = await run(plain, new EncryptStream(key));
    assert.equal(enc.length, encryptedSize(size));
    assert.deepEqual(await run(enc, new DecryptStream(key)), plain);
  });
}

test("rejects wrong key, tampering, truncation and reordering", async () => {
  const plain = randomBytes(2 * CHUNK + 10);
  const enc = await run(plain, new EncryptStream(key));
  await assert.rejects(run(enc, new DecryptStream(randomBytes(32))));
  const tampered = Buffer.from(enc); tampered[100] ^= 1;
  await assert.rejects(run(tampered, new DecryptStream(key)));
  const firstChunkEnd = 4 + 16 + CHUNK + 16;
  await assert.rejects(run(enc.subarray(0, firstChunkEnd), new DecryptStream(key)), /incomplete|truncated/);
  const c1 = enc.subarray(4, firstChunkEnd), c2 = enc.subarray(firstChunkEnd, 2 * firstChunkEnd - 4);
  await assert.rejects(run(Buffer.concat([enc.subarray(0, 4), c2, c1, enc.subarray(2 * firstChunkEnd - 4)]), new DecryptStream(key)));
});

test("metadata seal/open", () => {
  const m: Meta = { kind: "file", name: "über photo.jpg", mime: "image/jpeg", size: 42, sentAt: 1 };
  assert.deepEqual(openMeta(key, sealMeta(key, m)), m);
  assert.throws(() => openMeta(randomBytes(32), sealMeta(key, m)));
});

/** Fixed vector shared with the Android unit tests (docs/test-vectors.json). */
test("matches the shared cross-platform test vector", async () => {
  const vecPath = join(__dirname, "../../../docs/test-vectors.json");
  const k = Buffer.alloc(32, 7);
  let n = 0; const nonces = () => { const b = Buffer.alloc(12); b.writeUInt32BE(++n, 8); return b; };
  const plain = Buffer.from("Ferry test vector — hello phone! ".repeat(40000), "utf8"); // > 1 MiB: two chunks
  const enc = await run(plain, new EncryptStream(k, nonces));
  const meta: Meta = { kind: "file", name: "vector.txt", mime: "text/plain", size: plain.length, sentAt: 1734567890123 };
  const metaNonce = Buffer.alloc(12, 9);
  const vec = { key: k.toString("base64"), meta: sealMeta(k, meta, metaNonce), metaJson: JSON.stringify(meta), plainSha256: sha(plain), plainLength: plain.length, encrypted: enc.toString("base64") };
  if (!existsSync(vecPath) || process.env.UPDATE_VECTORS) writeFileSync(vecPath, JSON.stringify(vec, null, 1));
  const committed = JSON.parse(readFileSync(vecPath, "utf8"));
  assert.equal(committed.encrypted, vec.encrypted);
  assert.equal(committed.meta, vec.meta);
  assert.deepEqual(await run(Buffer.from(committed.encrypted, "base64"), new DecryptStream(k)), plain);
});
function sha(b: Buffer) { return require("node:crypto").createHash("sha256").update(b).digest("hex"); }

test("end to end through a real relay: pair, send file + text, receive, ack", async () => {
  const relayMod = await import("../../../server/dist/server.js" as string) as typeof import("../../../server/dist/server.js", { with: { "resolution-mode": "import" } });
  const dir = mkdtempSync(join(tmpdir(), "ferry-e2e-"));
  const relay = relayMod.createRelay({ dataDir: join(dir, "relay"), accessKey: "k-123456789012", maxFileBytes: 64 * 1024 * 1024, groupQuotaBytes: 128 * 1024 * 1024, ttlMs: 60_000, requestsPerMinute: 10_000 });
  await new Promise<void>((r) => relay.server.listen(0, "127.0.0.1", () => r()));
  const server = `http://127.0.0.1:${(relay.server.address() as import("node:net").AddressInfo).port}`;
  try {
    const groupKey = randomBytes(32);
    const start = await api<{ pairId: string; code: string; device: { id: string; token: string } }>(server, "POST", "/v1/pair/start", { headers: { "x-ferry-access": "k-123456789012" }, body: { deviceName: "PC", platform: "windows" } });
    const done = await api<{ device: { id: string; token: string } }>(server, "POST", "/v1/pair/complete", { body: { pairId: start.pairId, code: start.code, deviceName: "Phone", platform: "android" } });

    const events: RelayEvent[] = [];
    const pc = new RelayClient({ server, token: start.device.token, deviceId: start.device.id, groupKey }, (e) => events.push(e));
    const phone = new RelayClient({ server, token: done.device.token, deviceId: done.device.id, groupKey }, () => {});
    pc.connect();
    await new Promise((r) => setTimeout(r, 200));

    const src = join(dir, "photo.bin"); const data = randomBytes(5 * 1024 * 1024 + 3); writeFileSync(src, data);
    let lastProgress = 0;
    await phone.send(pc.deviceId, { kind: "file", name: "photo.bin", mime: "application/octet-stream", size: data.length, sentAt: Date.now() }, src, (s) => { lastProgress = s; });
    assert.equal(lastProgress, data.length);
    await phone.send(pc.deviceId, { kind: "text", name: "Text", mime: "text/plain", size: 5, sentAt: Date.now() }, Buffer.from("héllo"));
    await new Promise((r) => setTimeout(r, 200));
    assert.equal(events.filter((e) => e.type === "transfer").length, 2);

    const pending = await pc.pending();
    assert.equal(pending.length, 2);
    const fileT = pending.find((t) => pc.openMeta(t).kind === "file")!;
    const textT = pending.find((t) => pc.openMeta(t).kind === "text")!;
    assert.equal(pc.openMeta(fileT).name, "photo.bin");
    const out = join(dir, "received.bin");
    await pc.receive(fileT, out);
    assert.deepEqual(readFileSync(out), data);
    assert.equal(await pc.receiveText(textT), "héllo");
    await pc.ack(fileT.id); await pc.ack(textT.id);
    assert.equal((await pc.pending()).length, 0);
    pc.disconnect();
  } finally {
    await relay.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
