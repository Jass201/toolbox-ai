// Renderer UI (no Node access; talks to the main process through window.ferry).
interface DeviceInfo { id: string; name: string; platform: string; online: boolean; lastSeen: number }
interface HistoryItem { id: string; direction: "in" | "out"; kind: string; name: string; size: number; peer: string; at: number; status: string; progress: number; path?: string; error?: string }
interface AppState { paired: boolean; online: boolean; devices: DeviceInfo[]; me?: string; history: HistoryItem[]; server: string; deviceName: string; downloadDir: string; autoStart: boolean; copyText: boolean; version: string }
interface FerryApi {
  state(): Promise<AppState>;
  pair(server: string, accessKey: string, deviceName: string): Promise<{ qr: string; code: string; expiresAt: number }>;
  sendFiles(files: File[], to?: string): Promise<void>; pickAndSend(): Promise<void>; sendText(t: string): Promise<void>; sendClipboard(): Promise<void>;
  openItem(p: string): Promise<void>; showItem(p: string): Promise<void>; openDownloads(): Promise<void>; copy(t: string): Promise<void>;
  unpair(id: string): Promise<void>; rename(n: string): Promise<void>; setSettings(s: Record<string, boolean>): Promise<void>; pickDownloadDir(): Promise<string>;
  clearHistory(): Promise<void>; checkUpdate(): Promise<void>; on(channel: string, cb: (p: unknown) => void): void;
}
// Note: `ferry` is already a global (exposed by the preload), so the bridge is read under a different name.
const bridge = (window as unknown as { ferry?: FerryApi }).ferry as FerryApi;
const $ = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;
let state: AppState;
let countdown: number | undefined;

function fmtSize(n: number): string {
  if (n < 1024) return `${n} B`; if (n < 1048576) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1073741824) return `${(n / 1048576).toFixed(1)} MB`; return `${(n / 1073741824).toFixed(2)} GB`;
}
function ago(t: number): string {
  const s = Math.round((Date.now() - t) / 1000);
  if (s < 60) return "just now"; if (s < 3600) return `${Math.floor(s / 60)} min ago`; if (s < 86400) return `${Math.floor(s / 3600)} h ago`;
  return new Date(t).toLocaleDateString();
}
function el(tag: string, cls?: string, text?: string): HTMLElement { const e = document.createElement(tag); if (cls) e.className = cls; if (text !== undefined) e.textContent = text; return e; }
function button(label: string, cls: string, onClick: () => void): HTMLButtonElement { const b = el("button", cls, label) as HTMLButtonElement; b.onclick = onClick; return b; }

function showScreen(): void {
  $("pair").classList.toggle("hidden", state.paired && !pairingVisible);
  $("main").classList.toggle("hidden", !state.paired || pairingVisible);
}
let pairingVisible = false;

function renderStatus(): void {
  const s = $("status"); s.classList.toggle("online", state.online);
  const phones = state.devices.filter((d) => d.id !== state.me);
  $("status-text").textContent = !state.online ? "Offline — reconnecting…" : phones.length === 0 ? "Connected · no phone paired" : `Connected · ${phones.filter((p) => p.online).length ? "phone online" : "phone offline (files wait for it)"}`;
}

function renderDevices(): void {
  const ul = $("devices"); ul.replaceChildren();
  for (const d of state.devices) {
    const li = el("li");
    const dot = el("span", "dot"); dot.style.background = d.online ? "var(--ok)" : "var(--muted)";
    const info = el("div", "name"); info.append(el("div", "", d.name + (d.id === state.me ? " (this PC)" : "")), el("div", "sub", d.online ? "online" : `seen ${ago(d.lastSeen)}`));
    li.append(dot, info);
    if (d.id !== state.me) li.append(button("Unpair", "text danger", async () => { if (confirm(`Unpair ${d.name}? It will need to scan a new QR code to reconnect.`)) await bridge.unpair(d.id); }));
    ul.append(li);
  }
}

function renderHistory(): void {
  const ul = $("history"); ul.replaceChildren();
  if (state.history.length === 0) { ul.append(el("li", "muted", "Nothing sent or received yet.")); return; }
  for (const h of state.history.slice(0, 100)) {
    const li = el("li", h.status === "failed" ? "failed" : "");
    li.append(el("div", "dir", h.direction === "in" ? "↓" : "↑"));
    const mid = el("div");
    mid.append(el("div", "title", h.kind === "text" ? `“${h.name}”` : h.name));
    const meta = h.status === "failed" ? `Failed: ${h.error ?? "unknown error"}` : `${h.direction === "in" ? "From" : "To"} ${h.peer} · ${h.kind === "text" ? "text" : fmtSize(h.size)} · ${h.status === "transferring" ? `${Math.round(h.progress * 100)}%` : ago(h.at)}`;
    mid.append(el("div", "meta", meta));
    if (h.status === "transferring") { const bar = el("div", "bar"); const fill = el("div"); fill.style.width = `${Math.round(h.progress * 100)}%`; bar.append(fill); mid.append(bar); }
    li.append(mid);
    const actions = el("div", "actions");
    if (h.status === "done" && h.direction === "in" && h.path) { actions.append(button("Open", "text", () => void bridge.openItem(h.path!)), button("Show", "text", () => void bridge.showItem(h.path!))); }
    if (h.status === "done" && h.kind === "text" && h.direction === "in") actions.append(button("Copy", "text", () => void bridge.copy(h.name)));
    li.append(actions);
    ul.append(li);
  }
}

function renderAll(): void { showScreen(); renderStatus(); renderDevices(); renderHistory(); }

async function startPairing(): Promise<void> {
  $("pf-error").textContent = "";
  ($("pf-go") as HTMLButtonElement).disabled = true;
  try {
    const r = await bridge.pair($<HTMLInputElement>("pf-server").value || state.server, $<HTMLInputElement>("pf-key").value, $<HTMLInputElement>("pf-name").value);
    pairingVisible = true;
    $("pair-form").classList.add("hidden"); $("pair-qr").classList.remove("hidden");
    $<HTMLImageElement>("qr-img").src = r.qr; $("qr-code").textContent = r.code;
    clearInterval(countdown);
    countdown = window.setInterval(() => {
      const left = Math.max(0, r.expiresAt - Date.now());
      $("qr-left").textContent = `${Math.floor(left / 60000)}:${String(Math.floor(left / 1000) % 60).padStart(2, "0")}`;
    }, 500);
    showScreen();
  } catch (e) { $("pf-error").textContent = (e as Error).message.replace(/^Error invoking remote method '[^']+': (Error: )?/, ""); }
  finally { ($("pf-go") as HTMLButtonElement).disabled = false; }
}

function endPairingView(): void {
  pairingVisible = false; clearInterval(countdown);
  $("pair-qr").classList.add("hidden"); $("pair-form").classList.remove("hidden");
}

async function refresh(): Promise<void> {
  try { state = await bridge.state(); renderAll(); }
  catch (e) { showFatal(`Ferry couldn't load its settings: ${(e as Error).message}`); }
}

/** Never leave a blank window: show the problem and where the log is. */
function showFatal(message: string): void {
  $("main").classList.add("hidden");
  $("pair").classList.remove("hidden");
  $("pair-form").classList.remove("hidden");
  $("pf-error").textContent = message + " — details are in %APPDATA%\\Ferry\\bridge.log";
}

function wire(): void {
  $("pf-go").onclick = () => void startPairing();
  $("qr-cancel").onclick = () => { endPairingView(); void refresh(); };
  $("add-phone").onclick = () => void startPairing();
  $("pick").onclick = () => void bridge.pickAndSend();
  $("send-clip").onclick = () => void bridge.sendClipboard();
  $("open-downloads").onclick = () => void bridge.openDownloads();
  $("clear-history").onclick = () => void bridge.clearHistory();
  const sendTyped = () => { const i = $<HTMLInputElement>("text-input"); if (i.value.trim()) { void bridge.sendText(i.value); i.value = ""; } };
  $("text-go").onclick = sendTyped;
  $("text-input").addEventListener("keydown", (e) => { if ((e as KeyboardEvent).key === "Enter") sendTyped(); });

  const drop = $("drop");
  for (const ev of ["dragenter", "dragover"]) document.addEventListener(ev, (e) => { e.preventDefault(); drop.classList.add("over"); });
  for (const ev of ["dragleave", "drop"]) document.addEventListener(ev, (e) => { e.preventDefault(); if (ev === "drop" || (e as DragEvent).relatedTarget === null) drop.classList.remove("over"); });
  document.addEventListener("drop", (e) => { const files = Array.from((e as DragEvent).dataTransfer?.files ?? []); if (files.length && state.paired) void bridge.sendFiles(files); });

  const dlg = $<HTMLDialogElement>("settings");
  $("open-settings").onclick = () => {
    $<HTMLInputElement>("s-name").value = state.deviceName; $<HTMLInputElement>("s-dir").value = state.downloadDir;
    $<HTMLInputElement>("s-autostart").checked = state.autoStart; $<HTMLInputElement>("s-copytext").checked = state.copyText;
    $("s-server").textContent = state.server; $("s-version").textContent = state.version; dlg.showModal();
  };
  $("s-close").onclick = () => dlg.close();
  $("s-rename").onclick = () => void bridge.rename($<HTMLInputElement>("s-name").value.trim());
  $("s-pickdir").onclick = async () => { $<HTMLInputElement>("s-dir").value = await bridge.pickDownloadDir(); };
  $("s-autostart").onchange = () => void bridge.setSettings({ autoStart: $<HTMLInputElement>("s-autostart").checked });
  $("s-copytext").onchange = () => void bridge.setSettings({ copyText: $<HTMLInputElement>("s-copytext").checked });
  $("s-update").onclick = () => void bridge.checkUpdate();
  $("s-unpair").onclick = async () => { if (state.me && confirm("Unpair this PC? You'll need to pair again to use Ferry.")) { await bridge.unpair(state.me); dlg.close(); } };

  bridge.on("history", (h) => { state.history = h as HistoryItem[]; renderHistory(); });
  bridge.on("devices", (d) => { const p = d as { devices: DeviceInfo[]; me: string }; state.devices = p.devices; state.me = p.me; renderDevices(); renderStatus(); });
  bridge.on("status", (s) => { const p = s as { online: boolean; paired: boolean; reason?: string }; state.online = p.online; state.paired = p.paired; if (p.reason) $("pf-error").textContent = p.reason; renderAll(); });
  bridge.on("paired", () => { endPairingView(); void refresh(); });
  bridge.on("pair-expired", () => { endPairingView(); $("pf-error").textContent = "The code expired. Try again."; void refresh(); });
  setInterval(() => { renderDevices(); renderHistory(); }, 30_000);
}

window.addEventListener("error", (e) => showFatal(e.message));
window.addEventListener("unhandledrejection", (e) => showFatal(String((e as PromiseRejectionEvent).reason?.message ?? (e as PromiseRejectionEvent).reason)));
if (!bridge) {
  showFatal("Ferry's window couldn't connect to the app (preload bridge missing)");
} else {
  wire();
  void refresh();
}
