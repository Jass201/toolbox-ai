# Ferry protocol (v1)

Ferry moves files between your devices through a small relay server. Everything a user sends is
end-to-end encrypted: the relay stores and forwards ciphertext and can't read names, contents or text.

## Pairing and keys

1. The computer creates a **group** on the relay (`POST /v1/pair/start`, authorised by the server's
   access key) and generates a random 32-byte **group key** locally. The key never goes to the relay.
2. It shows a QR code: `ferry://pair?s=<server url>&p=<pairId>&c=<6-digit code>&k=<group key, base64url>`.
3. The phone scans it and calls `POST /v1/pair/complete` with the pair id and code. Both devices now
   hold a device token for the relay and the shared group key. Codes expire after 10 minutes and allow
   5 attempts.
4. More devices join the same group by starting another pairing from an existing device (authorised by
   its device token); the QR carries the same group key.

## Encryption

AES-256-GCM with the group key.

**Metadata** (`X-Ferry-Meta` header): `base64url(nonce[12] || ciphertext+tag)`, AAD = `ferry-meta-v1`,
plaintext = UTF-8 JSON:

```json
{"kind":"file|text|app","name":"photo.jpg","mime":"image/jpeg","size":123456,"text":null,"sentAt":1734567890123}
```

**Body stream**: magic `FRY1` (4 bytes), then chunks. Each chunk: `u32 BE length L` (ciphertext+tag),
`nonce[12]`, `L bytes`. Plaintext chunks are 1 MiB except the last (which may be empty).
AAD per chunk = `u64 BE chunk index || u8 final` (final = 1 only on the last chunk). Readers must reject
out-of-order chunks and a stream that ends without a final chunk (truncation protection).

`docs/test-vectors.json` contains a fixed vector that both the Android (JVM) and desktop (Node) test
suites decrypt, so the two implementations stay compatible.

## Relay API

All endpoints except pairing need `Authorization: Bearer <device token>`.

| Method & path | Purpose |
|---|---|
| `POST /v1/pair/start` | Start a pairing. Header `X-Ferry-Access: <server access key>` (new group) or a device token (add to own group). Body `{deviceName, platform}`. Returns `{pairId, code, expiresAt, device?: {id, token, groupId}}` |
| `GET /v1/pair/:pairId` | Initiator polls until `{completed: true}` |
| `POST /v1/pair/complete` | Body `{pairId, code, deviceName, platform}` → `{device: {id, token, groupId}}` |
| `GET /v1/devices` | Devices in my group, with `online` and `lastSeen` |
| `PATCH /v1/devices/me` | Body `{name}` |
| `DELETE /v1/devices/:id` | Unpair a device (or yourself) |
| `POST /v1/transfers?to=<deviceId|all>` | Upload an encrypted body; header `X-Ferry-Meta`. Returns `{transfer}` |
| `GET /v1/transfers` | Transfers waiting for me |
| `GET /v1/transfers/:id/content` | Download the encrypted body |
| `DELETE /v1/transfers/:id` | Recipient: mark received. Sender: cancel. Deleted when every recipient has it |
| `GET /v1/ws` | WebSocket (token in `Authorization` header or `?token=`). Events: `transfer`, `transfer-removed`, `devices` |

Limits are configurable: max file size, per-group storage quota, transfer expiry (default 24 h),
request rate per device.
