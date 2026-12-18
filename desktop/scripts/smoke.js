// Launches the packaged Windows app with Playwright and checks that a usable screen appears.
// Run after `electron-builder --dir/--win`: node scripts/smoke.js release/win-unpacked/Ferry.exe
const { _electron } = require("playwright-core");
const fs = require("fs");
const path = require("path");

(async () => {
  const exe = process.argv[2];
  const userData = fs.mkdtempSync(path.join(require("os").tmpdir(), "ferry-smoke-"));
  const app = await _electron.launch({ executablePath: exe, args: [`--user-data-dir=${userData}`], timeout: 60_000 });
  const logs = [];
  try {
    const win = await app.firstWindow({ timeout: 60_000 });
    win.on("console", (m) => logs.push(`[${m.type()}] ${m.text()}`));
    win.on("pageerror", (e) => logs.push(`[pageerror] ${e.message}`));
    await win.waitForSelector("#pair:not(.hidden) #pf-go", { timeout: 30_000 });
    const hasBridge = await win.evaluate(() => typeof window.ferry === "object" && typeof window.ferry.state === "function");
    const error = (await win.textContent("#pf-error"))?.trim();
    await win.screenshot({ path: "release/smoke.png" });
    console.log("bridge:", hasBridge, "| error text:", JSON.stringify(error));
    if (!hasBridge) throw new Error("window.ferry bridge missing");
    if (error) throw new Error(`Pairing screen shows an error: ${error}`);
    // Pairing against an unreachable relay must show a readable error, not hang or go blank.
    await win.fill("#pf-server", "https://127.0.0.1:9");
    await win.fill("#pf-key", "x");
    await win.click("#pf-go");
    await win.waitForFunction(() => (document.querySelector("#pf-error")?.textContent ?? "").length > 0, null, { timeout: 30_000 });
    console.log("pair error shown:", (await win.textContent("#pf-error")).trim());
    console.log("SMOKE TEST PASSED");
  } catch (e) {
    console.error("SMOKE TEST FAILED:", e.message);
    console.error(logs.join("\n"));
    for (const log of [path.join(userData, "ferry.log"), path.join(process.env.APPDATA || "", "Ferry", "ferry.log")]) {
      if (fs.existsSync(log)) console.error(`${log}:\n` + fs.readFileSync(log, "utf8"));
    }
    process.exitCode = 1;
  } finally {
    await app.close().catch(() => {});
  }
})();
