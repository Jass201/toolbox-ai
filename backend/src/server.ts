import express from "express";
import multer from "multer";
import { tmpdir } from "node:os";
import { artifactPath, getBuild, startJanitor, submit } from "./builds.js";
import { audit, auth, rateLimit, type AuthedRequest } from "./security.js";

/**
 * TOOLBOX AI gateway.
 *  POST /v1/ai/messages        — model-provider abstraction; provider keys live only here
 *  POST /v1/builds             — submit a generated project (multipart: spec, project.zip)
 *  GET  /v1/builds/:id         — status, stage, log, artifacts + SHA-256
 *  GET  /v1/builds/:id/artifacts/:name — download an APK
 * Deploy behind HTTPS (TLS terminates at your load balancer / reverse proxy).
 */
const app = express();
app.disable("x-powered-by");
app.use(express.json({ limit: "12mb" }));
const upload = multer({ dest: tmpdir(), limits: { fileSize: 50 * 1024 * 1024, files: 1, fields: 4 } });

const PROVIDER = process.env.AI_PROVIDER ?? "anthropic";
const ANTHROPIC_KEY = process.env.ANTHROPIC_API_KEY ?? "";
const ALLOWED_MODELS = new Set((process.env.ALLOWED_MODELS ?? "claude-sonnet-5-5,claude-opus-5-5,claude-haiku-5-5").split(","));
const MAX_TOKENS = Number(process.env.MAX_OUTPUT_TOKENS ?? 16000);

app.get("/healthz", (_req, res) => { res.json({ ok: true }); });

app.post("/v1/ai/messages", auth, rateLimit("ai", Number(process.env.AI_RPM ?? 30)), async (req: AuthedRequest, res) => {
  const body = req.body as { model?: string; max_tokens?: number; system?: string; messages?: unknown[]; temperature?: number };
  if (!body || !Array.isArray(body.messages) || body.messages.length === 0) { res.status(400).json({ error: { message: "messages required" } }); return; }
  const model = body.model && ALLOWED_MODELS.has(body.model) ? body.model : [...ALLOWED_MODELS][0];
  const payload = { model, max_tokens: Math.min(Number(body.max_tokens ?? 4000), MAX_TOKENS), system: body.system, messages: body.messages, temperature: body.temperature };
  try {
    if (PROVIDER !== "anthropic") throw new Error(`Provider ${PROVIDER} not configured`);
    const r = await fetch("https://api.anthropic.com/v1/messages", {
      method: "POST",
      headers: { "content-type": "application/json", "x-api-key": ANTHROPIC_KEY, "anthropic-version": "2023-06-01" },
      body: JSON.stringify(payload),
    });
    const text = await r.text();
    await audit("ai.request", req.userId, { model, status: r.status }); // usage tracking; prompt content is not logged
    res.status(r.status).type("application/json").send(text);
  } catch (e) {
    res.status(502).json({ error: { message: `Upstream error: ${(e as Error).message}` } });
  }
});

app.post("/v1/builds", auth, rateLimit("build", Number(process.env.BUILD_RPM ?? 3)), upload.single("project"), async (req: AuthedRequest, res) => {
  if (!req.file) { res.status(400).json({ error: { message: "project zip required" } }); return; }
  const b = await submit(req.userId!, req.file.path);
  res.status(202).json(publicBuild(b));
});

app.get("/v1/builds/:id", auth, (req: AuthedRequest, res) => {
  const b = getBuild(req.params.id, req.userId!);
  if (!b) { res.status(404).json({ error: { message: "not found" } }); return; }
  res.json(publicBuild(b));
});

app.get("/v1/builds/:id/artifacts/:name", auth, (req: AuthedRequest, res) => {
  const b = getBuild(req.params.id, req.userId!);
  const p = b ? artifactPath(b, req.params.name) : null;
  if (!b || !p) { res.status(404).json({ error: { message: "not found" } }); return; }
  void audit("build.download", req.userId, { id: b.id, artifact: req.params.name });
  res.download(p, req.params.name);
});

function publicBuild(b: ReturnType<typeof getBuild> & object) {
  const { owner: _owner, createdAt: _c, ...rest } = b;
  return rest;
}

startJanitor();
const port = Number(process.env.PORT ?? 8080);
app.listen(port, () => console.log(`TOOLBOX AI gateway listening on :${port}`));
