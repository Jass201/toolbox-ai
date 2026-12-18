import { createRelay } from "./server.js";

const accessKey = process.env.FERRY_ACCESS_KEY ?? "";
if (accessKey.length < 12) {
  console.error("Set FERRY_ACCESS_KEY to a secret of at least 12 characters. You'll enter it once in the Windows app when pairing.");
  process.exit(1);
}

const mb = (name: string, def: number) => Number(process.env[name] ?? def) * 1024 * 1024;
const relay = createRelay({
  dataDir: process.env.FERRY_DATA_DIR ?? "/data",
  accessKey,
  maxFileBytes: mb("FERRY_MAX_FILE_MB", 4096),
  groupQuotaBytes: mb("FERRY_GROUP_QUOTA_MB", 10240),
  ttlMs: Number(process.env.FERRY_TTL_HOURS ?? 24) * 3_600_000,
  requestsPerMinute: Number(process.env.FERRY_RPM ?? 600),
});

const port = Number(process.env.PORT ?? 8080);
relay.server.requestTimeout = 0; // large uploads over slow links
relay.server.listen(port, () => console.log(`Ferry relay listening on :${port}`));
const stop = () => relay.close().then(() => process.exit(0));
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
