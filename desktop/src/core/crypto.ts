import { createCipheriv, createDecipheriv, randomBytes } from "node:crypto";
import { Transform, type TransformCallback } from "node:stream";

/** Ferry v1 encryption — see docs/PROTOCOL.md. Must stay byte-compatible with the Android implementation. */
export const MAGIC = Buffer.from("FRY1");
export const CHUNK = 1024 * 1024;
const META_AAD = Buffer.from("ferry-meta-v1");

export interface Meta { kind: "file" | "text" | "app"; name: string; mime: string; size: number; text?: string | null; sentAt: number }

export type NonceSource = () => Buffer;
const randomNonce: NonceSource = () => randomBytes(12);

function chunkAad(index: number, final: boolean): Buffer {
  const b = Buffer.alloc(9);
  b.writeBigUInt64BE(BigInt(index), 0);
  b[8] = final ? 1 : 0;
  return b;
}

function sealChunk(key: Buffer, plain: Buffer, index: number, final: boolean, nonce: Buffer): Buffer {
  const c = createCipheriv("aes-256-gcm", key, nonce);
  c.setAAD(chunkAad(index, final));
  const ct = Buffer.concat([c.update(plain), c.final(), c.getAuthTag()]);
  const len = Buffer.alloc(4); len.writeUInt32BE(ct.length, 0);
  return Buffer.concat([len, nonce, ct]);
}

export function sealMeta(key: Buffer, meta: Meta, nonce: Buffer = randomNonce()): string {
  const c = createCipheriv("aes-256-gcm", key, nonce);
  c.setAAD(META_AAD);
  const ct = Buffer.concat([c.update(Buffer.from(JSON.stringify(meta), "utf8")), c.final(), c.getAuthTag()]);
  return Buffer.concat([nonce, ct]).toString("base64url");
}

export function openMeta(key: Buffer, sealed: string): Meta {
  const raw = Buffer.from(sealed, "base64url");
  if (raw.length < 12 + 16) throw new Error("Bad metadata");
  const d = createDecipheriv("aes-256-gcm", key, raw.subarray(0, 12));
  d.setAAD(META_AAD);
  d.setAuthTag(raw.subarray(raw.length - 16));
  const plain = Buffer.concat([d.update(raw.subarray(12, raw.length - 16)), d.final()]);
  return JSON.parse(plain.toString("utf8")) as Meta;
}

/** Encrypting transform: plaintext in, FRY1 stream out. Holds back one chunk so the last one is flagged final. */
export class EncryptStream extends Transform {
  private buf: Buffer = Buffer.alloc(0);
  private index = 0;
  private started = false;
  constructor(private readonly key: Buffer, private readonly nonce: NonceSource = randomNonce) { super(); }

  _transform(data: Buffer, _enc: BufferEncoding, cb: TransformCallback): void {
    if (!this.started) { this.push(MAGIC); this.started = true; }
    this.buf = this.buf.length ? Buffer.concat([this.buf, data]) : data;
    // Emit full chunks, but always keep at least one byte back so the final chunk is known at flush.
    while (this.buf.length > CHUNK) {
      this.push(sealChunk(this.key, this.buf.subarray(0, CHUNK), this.index++, false, this.nonce()));
      this.buf = this.buf.subarray(CHUNK);
    }
    cb();
  }

  _flush(cb: TransformCallback): void {
    if (!this.started) this.push(MAGIC);
    this.push(sealChunk(this.key, this.buf, this.index++, true, this.nonce()));
    cb();
  }
}

/** Decrypting transform: FRY1 stream in, plaintext out. Rejects tampering, reordering and truncation. */
export class DecryptStream extends Transform {
  private buf: Buffer = Buffer.alloc(0);
  private index = 0;
  private gotMagic = false;
  private finished = false;
  constructor(private readonly key: Buffer) { super(); }

  _transform(data: Buffer, _enc: BufferEncoding, cb: TransformCallback): void {
    this.buf = this.buf.length ? Buffer.concat([this.buf, data]) : data;
    try { this.drain(); cb(); } catch (e) { cb(e as Error); }
  }

  private drain(): void {
    if (!this.gotMagic) {
      if (this.buf.length < 4) return;
      if (!this.buf.subarray(0, 4).equals(MAGIC)) throw new Error("Not a Ferry v1 stream");
      this.buf = this.buf.subarray(4); this.gotMagic = true;
    }
    while (this.buf.length >= 16) {
      if (this.finished) throw new Error("Data after final chunk");
      const len = this.buf.readUInt32BE(0);
      if (len < 16 || len > CHUNK + 16) throw new Error("Corrupt chunk length");
      if (this.buf.length < 16 + len) return;
      const nonce = this.buf.subarray(4, 16);
      const ct = this.buf.subarray(16, 16 + len);
      this.buf = this.buf.subarray(16 + len);
      // A chunk is final iff decrypting with final=1 authenticates.
      const plain = this.open(ct, nonce, false) ?? this.open(ct, nonce, true);
      if (plain === null) throw new Error("Decryption failed — wrong key or damaged data");
      this.push(plain.data);
      this.index++;
      if (plain.final) this.finished = true;
    }
  }

  private open(ct: Buffer, nonce: Buffer, final: boolean): { data: Buffer; final: boolean } | null {
    try {
      const d = createDecipheriv("aes-256-gcm", this.key, nonce);
      d.setAAD(chunkAad(this.index, final));
      d.setAuthTag(ct.subarray(ct.length - 16));
      return { data: Buffer.concat([d.update(ct.subarray(0, ct.length - 16)), d.final()]), final };
    } catch { return null; }
  }

  _flush(cb: TransformCallback): void {
    if (!this.gotMagic || !this.finished || this.buf.length > 0) cb(new Error("Transfer is incomplete or truncated"));
    else cb();
  }
}

/** Size of the encrypted stream for a plaintext of n bytes. */
export function encryptedSize(n: number): number {
  const chunks = n === 0 ? 1 : Math.ceil(n / CHUNK);
  return 4 + n + chunks * (4 + 12 + 16);
}
