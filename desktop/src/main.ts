import { app, BrowserWindow, Tray, Menu, Notification, clipboard, dialog, ipcMain, nativeImage, safeStorage, shell } from "electron";
import { randomBytes } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { basename, extname, join, parse } from "node:path";
import * as QRCode from "qrcode";
import { RelayClient, api, pairingUri, type DeviceInfo, type RelayEvent, type TransferInfo } from "./core/client";
import type { Meta } from "./core/crypto";

// ---------------- Logging (%APPDATA%\\Ferry\\ferry.log) ----------------
import { appendFileSync } from "node:fs";
function log(...parts: unknown[]): void {
  try {
    const line = `${new Date().toISOString()} ${parts.map((p) => p instanceof Error ? (p.stack ?? p.message) : typeof p === "string" ? p : JSON.stringify(p)).join(" ")}\n`;
    appendFileSync(join(app.getPath("userData"), "ferry.log"), line);
  } catch { /* logging must never crash the app */ }
}
process.on("uncaughtException", (e) => log("uncaughtException", e));
process.on("unhandledRejection", (e) => log("unhandledRejection", e));

// ---------------- Config (secrets encrypted with Windows DPAPI via safeStorage) ----------------
interface Config { server?: string; deviceId?: string; token?: string; groupKey?: string; downloadDir?: string; autoStart?: boolean; copyText?: boolean; deviceName?: string }
const configPath = () => join(app.getPath("userData"), "config.json");
const SECRET_KEYS = ["token", "groupKey"] as const;

function loadConfig(): Config {
  if (!existsSync(configPath())) return {};
  const raw = JSON.parse(readFileSync(configPath(), "utf8")) as Record<string, string | boolean>;
  for (const k of SECRET_KEYS) if (typeof raw[k] === "string" && raw[`${k}Enc`]) raw[k] = safeStorage.decryptString(Buffer.from(raw[k] as string, "base64"));
  return raw as Config;
}
function saveConfig(c: Config): void {
  const out: Record<string, unknown> = { ...c };
  if (safeStorage.isEncryptionAvailable()) for (const k of SECRET_KEYS) if (c[k]) { out[k] = safeStorage.encryptString(c[k]!).toString("base64"); out[`${k}Enc`] = true; }
  mkdirSync(app.getPath("userData"), { recursive: true });
  writeFileSync(configPath(), JSON.stringify(out, null, 1));
}

let config: Config = {};
let client: RelayClient | null = null;
let win: BrowserWindow | null = null;
let tray: Tray | null = null;
let online = false;
let devices: DeviceInfo[] = [];

interface HistoryItem { id: string; direction: "in" | "out"; kind: string; name: string; size: number; peer: string; at: number; status: "queued" | "transferring" | "done" | "failed"; progress: number; path?: string; error?: string }
const history: HistoryItem[] = [];
const historyPath = () => join(app.getPath("userData"), "history.json");
const inFlight = new Set<string>();

const downloadDir = () => config.downloadDir || join(app.getPath("downloads"), "Ferry");
const peerName = (id: string) => devices.find((d) => d.id === id)?.name ?? "your phone";
const push = (channel: string, payload?: unknown) => win?.webContents.send(channel, payload);

function updateHistory(item: HistoryItem): void {
  const i = history.findIndex((h) => h.id === item.id);
  if (i >= 0) history[i] = item; else history.unshift(item);
  if (history.length > 300) history.length = 300;
  push("history", history);
  if (item.status === "done" || item.status === "failed") writeFileSync(historyPath(), JSON.stringify(history.filter((h) => h.status === "done" || h.status === "failed").slice(0, 300)));
}

function uniquePath(dir: string, name: string): string {
  mkdirSync(dir, { recursive: true });
  const safe = name.replace(/[<>:"/\\|?*\u0000-\u001f]/g, "_").replace(/[. ]+$/, "").slice(0, 180) || "file";
  const { name: base, ext } = parse(safe);
  let p = join(dir, safe); let n = 1;
  while (existsSync(p)) p = join(dir, `${base} (${n++})${ext}`);
  return p;
}

// ---------------- Receiving ----------------
async function receive(t: TransferInfo): Promise<void> {
  if (!client || inFlight.has(t.id)) return;
  inFlight.add(t.id);
  let meta: Meta;
  try { meta = client.openMeta(t); } catch { inFlight.delete(t.id); notify("Couldn't read an incoming transfer", "It was encrypted with a different key. Re-pair your phone."); return; }
  const item: HistoryItem = { id: t.id, direction: "in", kind: meta.kind, name: meta.name, size: meta.size, peer: peerName(t.from), at: Date.now(), status: "transferring", progress: 0 };
  updateHistory(item);
  try {
    if (meta.kind === "text") {
      const text = await client.receiveText(t);
      if (config.copyText !== false) clipboard.writeText(text);
      item.name = text.length > 80 ? text.slice(0, 80) + "…" : text;
      item.status = "done"; item.progress = 1; updateHistory(item);
      notify(`Text from ${item.peer}`, config.copyText !== false ? "Copied to clipboard" : item.name, () => showWindow());
    } else {
      const target = uniquePath(downloadDir(), meta.name);
      await client.receive(t, target, (got, total) => { item.progress = total ? got / total : 0; updateHistory(item); });
      item.path = target; item.status = "done"; item.progress = 1; updateHistory(item);
      notify(`${meta.kind === "app" ? "App" : "File"} from ${item.peer}`, basename(target), () => shell.showItemInFolder(target));
    }
    await client.ack(t.id);
  } catch (e) {
    item.status = "failed"; item.error = (e as Error).message; updateHistory(item);
  } finally { inFlight.delete(t.id); }
}

async function receivePending(): Promise<void> {
  if (!client) return;
  try { for (const t of await client.pending()) void receive(t); } catch { /* offline */ }
}

// ---------------- Sending ----------------
const mimeByExt: Record<string, string> = { ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".gif": "image/gif", ".webp": "image/webp", ".heic": "image/heic",
  ".mp4": "video/mp4", ".mov": "video/quicktime", ".mkv": "video/x-matroska", ".mp3": "audio/mpeg", ".wav": "audio/wav", ".pdf": "application/pdf", ".txt": "text/plain",
  ".zip": "application/zip", ".apk": "application/vnd.android.package-archive", ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation" };

function targetDevice(): string | null {
  const phones = devices.filter((d) => d.id !== client?.deviceId);
  return phones.length === 0 ? null : phones.length === 1 ? phones[0].id : "all";
}

async function sendFiles(paths: string[], to = targetDevice()): Promise<void> {
  if (!client) { showWindow(); return; }
  if (!to) { notify("No phone paired", "Pair your phone first."); showWindow(); return; }
  for (const p of paths) {
    let st; try { st = statSync(p); } catch { continue; }
    if (st.isDirectory()) { notify("Folders aren't supported yet", `Zip “${basename(p)}” first, then send the zip.`); continue; }
    const ext = extname(p).toLowerCase();
    const meta: Meta = { kind: ext === ".apk" ? "app" : "file", name: basename(p), mime: mimeByExt[ext] ?? "application/octet-stream", size: st.size, sentAt: Date.now() };
    const item: HistoryItem = { id: `out-${randomBytes(6).toString("hex")}`, direction: "out", kind: meta.kind, name: meta.name, size: st.size, peer: to === "all" ? "all devices" : peerName(to), at: Date.now(), status: "transferring", progress: 0, path: p };
    updateHistory(item);
    try {
      await client.send(to, meta, p, (sent, total) => { item.progress = total ? sent / total : 1; updateHistory(item); });
      item.status = "done"; item.progress = 1; updateHistory(item);
    } catch (e) { item.status = "failed"; item.error = (e as Error).message; updateHistory(item); }
  }
}

async function sendText(text: string): Promise<void> {
  const to = targetDevice();
  if (!client || !to || !text) return;
  const data = Buffer.from(text, "utf8");
  const item: HistoryItem = { id: `out-${randomBytes(6).toString("hex")}`, direction: "out", kind: "text", name: text.length > 80 ? text.slice(0, 80) + "…" : text, size: data.length, peer: to === "all" ? "all devices" : peerName(to), at: Date.now(), status: "transferring", progress: 0 };
  updateHistory(item);
  try { await client.send(to, { kind: "text", name: "Text", mime: "text/plain", size: data.length, sentAt: Date.now() }, data); item.status = "done"; item.progress = 1; }
  catch (e) { item.status = "failed"; item.error = (e as Error).message; }
  updateHistory(item);
}

// ---------------- Connection ----------------
async function refreshDevices(): Promise<void> {
  if (!client) return;
  try { devices = (await client.devices()).devices; push("devices", { devices, me: client.deviceId }); updateTray(); } catch (e) {
    if ((e as { status?: number }).status === 401) { resetPairing("This PC was unpaired."); }
  }
}

function onEvent(e: RelayEvent): void {
  if (e.type === "transfer") void receive(e.transfer);
  else if (e.type === "devices") void refreshDevices();
  else if (e.type === "hello" && e.pending > 0) void receivePending();
}

function startClient(): void {
  client?.disconnect();
  if (!config.server || !config.token || !config.deviceId || !config.groupKey) { client = null; return; }
  client = new RelayClient({ server: config.server, token: config.token, deviceId: config.deviceId, groupKey: Buffer.from(config.groupKey, "base64url") }, onEvent,
    (o) => { online = o; push("status", { online, paired: true }); updateTray(); if (o) { void refreshDevices(); void receivePending(); } });
  client.connect();
}

function resetPairing(reason?: string): void {
  client?.disconnect(); client = null; devices = [];
  config = { downloadDir: config.downloadDir, autoStart: config.autoStart, copyText: config.copyText, deviceName: config.deviceName, server: config.server };
  saveConfig(config);
  push("status", { online: false, paired: false, reason });
  updateTray();
}

// ---------------- Pairing ----------------
let pairPoll: NodeJS.Timeout | null = null;
async function beginPairing(server: string, accessKey: string, deviceName: string): Promise<{ qr: string; code: string; expiresAt: number }> {
  server = server.trim().replace(/\/$/, "");
  if (!/^https?:\/\//.test(server)) server = "https://" + server;
  let pairId: string, code: string, expiresAt: number;
  if (client && config.token) {
    ({ pairId, code, expiresAt } = await client.startPairing());
  } else {
    const r = await api<{ pairId: string; code: string; expiresAt: number; device: { id: string; token: string } }>(server, "POST", "/v1/pair/start",
      { headers: { "x-ferry-access": accessKey.trim() }, body: { deviceName: deviceName || "My PC", platform: "windows" } });
    ({ pairId, code, expiresAt } = r);
    config = { ...config, server, deviceId: r.device.id, token: r.device.token, groupKey: randomBytes(32).toString("base64url"), deviceName };
    saveConfig(config);
    startClient();
  }
  const uri = pairingUri(config.server!, pairId, code, Buffer.from(config.groupKey!, "base64url"));
  if (pairPoll) clearInterval(pairPoll);
  pairPoll = setInterval(async () => {
    try {
      const s = await client!.pairingStatus(pairId);
      if (s.completed) { clearInterval(pairPoll!); pairPoll = null; push("paired", s.device); void refreshDevices(); notify("Phone paired", `${s.device?.name ?? "Your phone"} is ready.`); }
      else if (s.expired) { clearInterval(pairPoll!); pairPoll = null; push("pair-expired"); }
    } catch { /* keep polling */ }
  }, 2000);
  return { qr: await QRCode.toDataURL(uri, { margin: 1, width: 320, errorCorrectionLevel: "M" }), code, expiresAt };
}

// ---------------- Windows integration ----------------
function notify(title: string, body: string, onClick?: () => void): void {
  if (!Notification.isSupported()) return;
  const n = new Notification({ title, body, icon: iconPath() });
  if (onClick) n.on("click", onClick);
  n.show();
}

const iconPath = () => join(__dirname, "..", "assets", "icon.png");

function installSendTo(): void {
  if (process.platform !== "win32" || !app.isPackaged) return;
  const link = join(app.getPath("appData"), "Microsoft", "Windows", "SendTo", "Ferry (send to phone).lnk");
  try { shell.writeShortcutLink(link, existsSync(link) ? "update" : "create", { target: process.execPath, args: "--send", description: "Send to your phone with Ferry", icon: process.execPath, iconIndex: 0 }); } catch { /* not fatal */ }
}

function applyAutoStart(): void {
  if (!app.isPackaged) return;
  app.setLoginItemSettings({ openAtLogin: config.autoStart !== false, args: ["--hidden"] });
}

function filesFromArgv(argv: string[]): string[] {
  const i = argv.indexOf("--send");
  return i >= 0 ? argv.slice(i + 1).filter((a) => !a.startsWith("--") && existsSync(a)) : [];
}

function showWindow(): void {
  if (!win) createWindow();
  win!.show(); win!.focus();
}

function createWindow(): void {
  win = new BrowserWindow({
    width: 980, height: 680, minWidth: 720, minHeight: 520, show: false, title: "Ferry", icon: iconPath(), autoHideMenuBar: true,
    backgroundColor: "#f7f5fb",
    webPreferences: { preload: join(__dirname, "preload.js"), contextIsolation: true, nodeIntegration: false, sandbox: true },
  });
  win.webContents.on("preload-error", (_e, path, error) => log("preload-error", path, error));
  win.webContents.on("console-message", (e) => { const m = e as unknown as { level?: string; message?: string }; if (m.level === "error" || m.level === "warning") log("renderer", m.level, m.message); });
  win.webContents.on("render-process-gone", (_e, d) => log("render-process-gone", d));
  win.webContents.on("did-fail-load", (_e, code, desc) => log("did-fail-load", code, desc));
  win.loadFile(join(__dirname, "renderer", "index.html"));
  win.on("close", (e) => { if (!quitting) { e.preventDefault(); win?.hide(); } });
  win.webContents.setWindowOpenHandler(({ url }) => { if (/^https:\/\//.test(url)) void shell.openExternal(url); return { action: "deny" }; });
  win.webContents.on("will-navigate", (e) => e.preventDefault());
}

function updateTray(): void {
  if (!tray) return;
  const phones = devices.filter((d) => d.id !== client?.deviceId);
  tray.setToolTip(`Ferry — ${!client ? "not paired" : online ? `connected${phones.length ? ` to ${phones.map((p) => p.name).join(", ")}` : ""}` : "offline"}`);
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: "Open Ferry", click: showWindow },
    { label: "Send files…", enabled: !!client, click: pickAndSend },
    { label: "Send clipboard text", enabled: !!client, click: async () => void sendText(await clipboard.readText()) },
    { label: "Open log file", click: () => void shell.openPath(join(app.getPath("userData"), "ferry.log")) },
    { label: "Open received files", click: () => { mkdirSync(downloadDir(), { recursive: true }); void shell.openPath(downloadDir()); } },
    { type: "separator" },
    { label: "Quit", click: () => { quitting = true; app.quit(); } },
  ]));
}

async function pickAndSend(): Promise<void> {
  const r = await dialog.showOpenDialog({ properties: ["openFile", "multiSelections"], title: "Send to phone" });
  if (!r.canceled) await sendFiles(r.filePaths);
}

// ---------------- Update check (GitHub "latest" release) ----------------
const UPDATE_REPO = "Jass201/toolbox-ai";
async function checkForUpdate(manual: boolean): Promise<void> {
  try {
    const r = await fetch(`https://api.github.com/repos/${UPDATE_REPO}/releases/tags/latest`, { headers: { accept: "application/vnd.github+json" } });
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    const rel = await r.json() as { body?: string; assets?: { name: string; browser_download_url: string }[] };
    const latest = rel.body?.match(/desktopVersion:\s*([\d.]+)/)?.[1];
    const asset = rel.assets?.find((a) => a.name.endsWith(".exe"));
    if (latest && asset && newer(latest, app.getVersion())) {
      const res = await dialog.showMessageBox({ type: "info", buttons: ["Download", "Later"], defaultId: 0, title: "Ferry update", message: `Ferry ${latest} is available (you have ${app.getVersion()}).`, detail: "Download and run the installer; your pairing and settings are kept." });
      if (res.response === 0) void shell.openExternal(asset.browser_download_url);
    } else if (manual) await dialog.showMessageBox({ type: "info", message: "You're on the latest version.", title: "Ferry" });
  } catch (e) { if (manual) await dialog.showMessageBox({ type: "warning", message: `Couldn't check for updates: ${(e as Error).message}`, title: "Ferry" }); }
}
function newer(a: string, b: string): boolean {
  const x = a.split(".").map(Number), y = b.split(".").map(Number);
  for (let i = 0; i < Math.max(x.length, y.length); i++) { if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) > (y[i] ?? 0); }
  return false;
}

// ---------------- IPC ----------------
function registerIpc(): void {
  ipcMain.handle("state", () => ({ paired: !!client, online, devices, me: client?.deviceId, history, server: config.server ?? "", deviceName: config.deviceName ?? "",
    downloadDir: downloadDir(), autoStart: config.autoStart !== false, copyText: config.copyText !== false, version: app.getVersion() }));
  ipcMain.handle("pair:start", (_e, a: { server: string; accessKey: string; deviceName: string }) => beginPairing(a.server, a.accessKey, a.deviceName));
  ipcMain.handle("send:files", (_e, paths: string[], to?: string) => sendFiles(paths, to));
  ipcMain.handle("send:pick", () => pickAndSend());
  ipcMain.handle("send:text", (_e, text: string) => sendText(text));
  ipcMain.handle("send:clipboard", async () => sendText(await clipboard.readText()));
  ipcMain.handle("open:item", (_e, p: string) => shell.openPath(p));
  ipcMain.handle("show:item", (_e, p: string) => shell.showItemInFolder(p));
  ipcMain.handle("open:downloads", () => { mkdirSync(downloadDir(), { recursive: true }); return shell.openPath(downloadDir()); });
  ipcMain.handle("copy", (_e, text: string) => clipboard.writeText(text));
  ipcMain.handle("device:unpair", async (_e, id: string) => { await client?.unpair(id); if (id === client?.deviceId) resetPairing(); else await refreshDevices(); });
  ipcMain.handle("device:rename", async (_e, name: string) => { config.deviceName = name; saveConfig(config); await client?.rename(name); await refreshDevices(); });
  ipcMain.handle("settings:set", (_e, s: { autoStart?: boolean; copyText?: boolean }) => { Object.assign(config, s); saveConfig(config); applyAutoStart(); });
  ipcMain.handle("settings:pickDownloadDir", async () => {
    const r = await dialog.showOpenDialog({ properties: ["openDirectory", "createDirectory"], defaultPath: downloadDir() });
    if (!r.canceled && r.filePaths[0]) { config.downloadDir = r.filePaths[0]; saveConfig(config); }
    return downloadDir();
  });
  ipcMain.handle("history:clear", () => { history.splice(0, history.length, ...history.filter((h) => h.status === "transferring")); writeFileSync(historyPath(), "[]"); push("history", history); });
  ipcMain.handle("update:check", () => checkForUpdate(true));
}

// ---------------- Lifecycle ----------------
let quitting = false;
if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on("second-instance", (_e, argv) => {
    const files = filesFromArgv(argv);
    if (files.length) void sendFiles(files); else showWindow();
  });

  app.whenReady().then(() => {
    log(`Ferry ${app.getVersion()} starting`, process.platform, process.versions.electron);
    app.setAppUserModelId("com.jass.ferry");
    config = loadConfig();
    try { history.push(...(JSON.parse(readFileSync(historyPath(), "utf8")) as HistoryItem[])); } catch { /* none yet */ }
    registerIpc();
    createWindow();
    tray = new Tray(nativeImage.createFromPath(iconPath()).resize({ width: 16, height: 16 }));
    tray.on("click", showWindow);
    updateTray();
    installSendTo();
    applyAutoStart();
    startClient();
    const startupFiles = filesFromArgv(process.argv);
    if (startupFiles.length) setTimeout(() => void sendFiles(startupFiles), 1500);
    if (!process.argv.includes("--hidden")) win!.once("ready-to-show", () => win!.show());
    setTimeout(() => void checkForUpdate(false), 10_000);
  }).catch((e) => { log("startup failed", e); dialog.showErrorBox("Ferry couldn't start", String((e as Error)?.stack ?? e)); });

  app.on("window-all-closed", () => { /* keep running in the tray */ });
  app.on("before-quit", () => { quitting = true; client?.disconnect(); });
}
