// Compiled as a classic script (see src/preload/tsconfig.json): sandboxed preloads only get a minimal require().
const { contextBridge, ipcRenderer, webUtils } = require("electron") as typeof import("electron");

/** The only bridge between the UI and the system. No Node access in the renderer. */
contextBridge.exposeInMainWorld("ferry", {
  state: () => ipcRenderer.invoke("state"),
  pair: (server: string, accessKey: string, deviceName: string) => ipcRenderer.invoke("pair:start", { server, accessKey, deviceName }),
  sendFiles: (files: File[], to?: string) => ipcRenderer.invoke("send:files", files.map((f) => webUtils.getPathForFile(f)).filter(Boolean), to),
  pickAndSend: () => ipcRenderer.invoke("send:pick"),
  sendText: (text: string) => ipcRenderer.invoke("send:text", text),
  sendClipboard: () => ipcRenderer.invoke("send:clipboard"),
  openItem: (p: string) => ipcRenderer.invoke("open:item", p),
  showItem: (p: string) => ipcRenderer.invoke("show:item", p),
  openDownloads: () => ipcRenderer.invoke("open:downloads"),
  copy: (t: string) => ipcRenderer.invoke("copy", t),
  unpair: (id: string) => ipcRenderer.invoke("device:unpair", id),
  rename: (name: string) => ipcRenderer.invoke("device:rename", name),
  setSettings: (s: Record<string, boolean>) => ipcRenderer.invoke("settings:set", s),
  pickDownloadDir: () => ipcRenderer.invoke("settings:pickDownloadDir"),
  clearHistory: () => ipcRenderer.invoke("history:clear"),
  checkUpdate: () => ipcRenderer.invoke("update:check"),
  on: (channel: string, cb: (payload: unknown) => void) => {
    const allowed = ["history", "devices", "status", "paired", "pair-expired"];
    if (allowed.includes(channel)) ipcRenderer.on(channel, (_e, p) => cb(p));
  },
});
