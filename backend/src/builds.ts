import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { createReadStream } from "node:fs";
import { mkdir, readdir, rename, rm, stat, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { inspectProject } from "./projectCheck.js";
import { audit, sha256 } from "./security.js";

export interface Build {
  id: string; owner: string; status: "queued" | "running" | "succeeded" | "failed";
  stage?: string; log: string; error?: string; artifacts: string[]; sha256: Record<string, string>; createdAt: number;
}

const ROOT = process.env.BUILD_ROOT ?? "/var/toolbox/builds";
const IMAGE = process.env.BUILDER_IMAGE ?? "toolbox-android-builder:latest";
const TIMEOUT_MS = Number(process.env.BUILD_TIMEOUT_MS ?? 20 * 60_000);
const MAX_CONCURRENT = Number(process.env.MAX_CONCURRENT_BUILDS ?? 2);

const builds = new Map<string, Build>();
const queue: string[] = [];
let running = 0;

export function getBuild(id: string, owner: string): Build | undefined {
  const b = builds.get(id); return b && b.owner === owner ? b : undefined;
}

export function artifactPath(b: Build, name: string): string | null {
  return b.artifacts.includes(name) ? join(ROOT, b.id, "out", name) : null;
}

export async function submit(owner: string, zipTmpPath: string): Promise<Build> {
  const id = randomUUID();
  const dir = join(ROOT, id); await mkdir(dir, { recursive: true });
  const zip = join(dir, "project.zip"); await rename(zipTmpPath, zip);
  const b: Build = { id, owner, status: "queued", log: "", artifacts: [], sha256: {}, createdAt: Date.now() };
  builds.set(id, b); queue.push(id); pump();
  await audit("build.submitted", owner, { id });
  return b;
}

function pump(): void {
  while (running < MAX_CONCURRENT && queue.length > 0) {
    const id = queue.shift()!; running++;
    run(builds.get(id)!).catch((e) => { const b = builds.get(id)!; b.status = "failed"; b.error = String(e?.message ?? e); })
      .finally(() => { running--; pump(); });
  }
}

/** Runs a command, streaming output into the build log; rejects on non-zero exit or timeout. */
function exec(b: Build, cmd: string, args: string[], timeoutMs: number): Promise<void> {
  return new Promise((resolve, reject) => {
    const p = spawn(cmd, args, { stdio: ["ignore", "pipe", "pipe"] });
    const onData = (d: Buffer) => { b.log += d.toString("utf8"); if (b.log.length > 400_000) b.log = b.log.slice(-300_000); };
    p.stdout.on("data", onData); p.stderr.on("data", onData);
    const t = setTimeout(() => { p.kill("SIGKILL"); reject(new Error("Build timed out")); }, timeoutMs);
    p.on("close", (code) => { clearTimeout(t); code === 0 ? resolve() : reject(new Error(`${b.stage} failed (exit ${code})`)); });
    p.on("error", (e) => { clearTimeout(t); reject(e); });
  });
}

async function run(b: Build): Promise<void> {
  const dir = join(ROOT, b.id);
  b.status = "running";
  try {
    b.stage = "validate";
    const check = await inspectProject(join(dir, "project.zip"));
    b.log += `Validated ${check.files.length} files\n`;
    if (!check.ok) throw new Error("Project rejected:\n" + check.errors.join("\n"));
    await mkdir(join(dir, "out"), { recursive: true });

    // The container has NO network: all allowed dependencies are pre-cached in the image's offline Gradle cache.
    // Resource limits, read-only root FS, dropped capabilities and an unprivileged user isolate the build.
    b.stage = "build";
    await exec(b, "docker", [
      "run", "--rm", "--network=none", "--cpus=2", "--memory=6g", "--pids-limit=512",
      "--read-only", "--tmpfs", "/tmp:rw,size=4g", "--tmpfs", "/work:rw,exec,size=4g",
      "--cap-drop=ALL", "--security-opt", "no-new-privileges", "--user", "10001:10001",
      "-v", `${join(dir, "project.zip")}:/in/project.zip:ro`, "-v", `${join(dir, "out")}:/out:rw`,
      IMAGE, "/opt/build.sh",
    ], TIMEOUT_MS);

    b.stage = "verify";
    for (const f of await readdir(join(dir, "out"))) {
      if (!f.endsWith(".apk")) continue;
      const p = join(dir, "out", f);
      if ((await stat(p)).size > 200 * 1024 * 1024) throw new Error(`${f} is unexpectedly large`);
      b.sha256[f] = await fileSha256(p); b.artifacts.push(f);
    }
    if (b.artifacts.length === 0) throw new Error("No APK produced");
    await writeFile(join(dir, "out", "SHA256SUMS"), Object.entries(b.sha256).map(([f, h]) => `${h}  ${f}`).join("\n") + "\n");
    b.status = "succeeded"; b.stage = "done";
    await audit("build.succeeded", b.owner, { id: b.id, artifacts: b.artifacts });
  } catch (e) {
    b.status = "failed"; b.error = (e as Error).message;
    await audit("build.failed", b.owner, { id: b.id, stage: b.stage });
  } finally {
    await rm(join(dir, "project.zip"), { force: true });
  }
}

function fileSha256(p: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    createReadStream(p).on("data", (c) => chunks.push(c as Buffer)).on("end", () => resolve(sha256(Buffer.concat(chunks)))).on("error", reject);
  });
}

/** Drop finished builds and their files after 7 days. */
export function startJanitor(): void {
  setInterval(async () => {
    const cutoff = Date.now() - 7 * 86_400_000;
    for (const [id, b] of builds) if (b.createdAt < cutoff && b.status !== "running") { builds.delete(id); await rm(join(ROOT, id), { recursive: true, force: true }); }
  }, 3_600_000).unref();
}
