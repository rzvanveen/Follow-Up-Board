const { app, BrowserWindow, ipcMain, shell, Menu, net, clipboard, nativeTheme } = require("electron");
const path = require("path");
const fs = require("fs");
let autoUpdater = null;
try { ({ autoUpdater } = require("electron-updater")); } catch {}

app.setName("Follow-Up Board");
app.setAppUserModelId("com.ryanvanveen.followupboard");

const dataDir = () => app.getPath("userData"); // %APPDATA%\Follow-Up Board
const windowFile = () => path.join(dataDir(), "window.json");
const themeFile = () => path.join(dataDir(), "theme.json");
const readJSON = (f, fb) => { try { return JSON.parse(fs.readFileSync(f, "utf8")); } catch { return fb; } };

// Requests to the Google Sheet go through here, so the page never hits browser cross-site limits.
ipcMain.handle("http", async (_e, { method, url, body }) => {
  if (!/^https:\/\/script\.google(usercontent)?\.com\//.test(url)) return { status: 0, text: "" };
  try {
    const r = await net.fetch(url, {
      method,
      body: body || undefined,
      headers: body ? { "Content-Type": "text/plain;charset=utf-8" } : undefined,
      redirect: "follow",
    });
    return { status: r.status, text: await r.text() };
  } catch {
    return { status: 0, text: "" };
  }
});

// The board saved by the earlier, offline version of this app (if any), so it can be copied to the sheet.
ipcMain.handle("legacy:load", () => readJSON(path.join(dataDir(), "board.json"), null));

ipcMain.on("app:version", (e) => { e.returnValue = app.getVersion(); });
ipcMain.on("update:install", () => { if (autoUpdater) autoUpdater.quitAndInstall(true, true); });
ipcMain.on("update:check", () => checkForUpdate());
ipcMain.handle("update:state", () => upd);

// Updates: GitHub releases are checked at start, every hour, and from "Check for updates" in Settings.
// A new version downloads quietly, installs when the app closes, or right away from "Restart to update".
let upd = { state: "" }; // last thing told to the page: checking, none, progress, ready, error or off
function tellUpdate(s) {
  // Once a version is ready it stays offered, unless a newer one starts downloading.
  if (upd.state === "ready" && s.state !== "ready" && !(s.state === "progress" && s.version !== upd.version)) return;
  upd = s;
  if (win && !win.isDestroyed()) win.webContents.send("update:state", s);
}
function checkForUpdate() {
  if (!autoUpdater || !app.isPackaged) { tellUpdate({ state: "off" }); return; }
  autoUpdater.checkForUpdates().catch(() => {}); // failures arrive through the "error" event
}
function startUpdates() {
  if (autoUpdater && app.isPackaged) {
    autoUpdater.autoDownload = true;
    autoUpdater.autoInstallOnAppQuit = true;
    autoUpdater.on("checking-for-update", () => tellUpdate({ state: "checking" }));
    autoUpdater.on("update-not-available", () => tellUpdate({ state: "none" }));
    autoUpdater.on("update-available", (i) => tellUpdate({ state: "progress", version: i.version, detail: "0" }));
    autoUpdater.on("download-progress", (p) => { if (upd.state === "progress") tellUpdate({ ...upd, detail: String(Math.round(p.percent)) }); });
    autoUpdater.on("update-downloaded", (i) => tellUpdate({ state: "ready", version: i.version }));
    autoUpdater.on("error", (e) => tellUpdate({ state: "error", detail: /net::|ENOTFOUND|ETIMEDOUT|ECONN/.test(String(e)) ? "no connection" : "GitHub didn't answer as expected" }));
    setInterval(checkForUpdate, 60 * 60 * 1000);
  }
  checkForUpdate();
}

let win;

// Light / Dark / Match device, chosen in the page's Settings. Kept here too, so the window opens in the right colour.
const useTheme = (choice) => { nativeTheme.themeSource = choice === "light" || choice === "dark" ? choice : "system"; };
const windowColor = () => (nativeTheme.shouldUseDarkColors ? "#12161c" : "#eef1f4");
ipcMain.on("theme:set", (_e, choice) => {
  useTheme(choice);
  try { fs.mkdirSync(dataDir(), { recursive: true }); fs.writeFileSync(themeFile(), JSON.stringify({ choice })); } catch {}
});
nativeTheme.on("updated", () => { if (win && !win.isDestroyed()) win.setBackgroundColor(windowColor()); });

ipcMain.on("win:focus", () => { if (win) { if (win.isMinimized()) win.restore(); win.show(); win.focus(); } });

function createWindow() {
  useTheme(readJSON(themeFile(), {}).choice);
  const b = readJSON(windowFile(), { width: 1400, height: 900 });
  win = new BrowserWindow({
    width: b.width, height: b.height, x: b.x, y: b.y,
    minWidth: 420, minHeight: 500,
    title: "Follow-Up Board",
    backgroundColor: windowColor(),
    autoHideMenuBar: true,
    webPreferences: { preload: path.join(__dirname, "preload.js"), contextIsolation: true, nodeIntegration: false, spellcheck: true },
  });
  if (b.maximized) win.maximize();
  win.loadFile(path.join(__dirname, "index.html"));
  win.on("page-title-updated", (e) => e.preventDefault());

  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^(mailto:|https?:)/i.test(url)) shell.openExternal(url);
    return { action: "deny" };
  });
  // Right-click menu: spelling suggestions on an underlined word, links, and cut/copy/paste.
  win.webContents.on("context-menu", (_e, p) => {
    const items = [];
    if (p.misspelledWord) {
      for (const s of p.dictionarySuggestions.slice(0, 6)) items.push({ label: s, click: () => win.webContents.replaceMisspelling(s) });
      if (!p.dictionarySuggestions.length) items.push({ label: "No suggestions", enabled: false });
      items.push({ label: "Add to dictionary", click: () => win.webContents.session.addWordToSpellCheckerDictionary(p.misspelledWord) });
      items.push({ type: "separator" });
    }
    if (/^https?:/i.test(p.linkURL || "")) {
      items.push({ label: "Open link", click: () => shell.openExternal(p.linkURL) }, { label: "Copy link", click: () => clipboard.writeText(p.linkURL) }, { type: "separator" });
    }
    if (p.isEditable) items.push({ role: "cut", enabled: p.editFlags.canCut }, { role: "copy", enabled: p.editFlags.canCopy }, { role: "paste", enabled: p.editFlags.canPaste }, { type: "separator" }, { role: "selectAll" });
    else if (p.selectionText) items.push({ role: "copy" });
    while (items.length && items[items.length - 1].type === "separator") items.pop();
    if (items.length) Menu.buildFromTemplate(items).popup({ window: win });
  });
  win.webContents.on("will-navigate", (e, url) => {
    if (!url.startsWith("file:")) { e.preventDefault(); if (/^(mailto:|https?:)/i.test(url)) shell.openExternal(url); }
  });
  win.on("close", () => {
    try { fs.mkdirSync(dataDir(), { recursive: true }); fs.writeFileSync(windowFile(), JSON.stringify({ ...win.getNormalBounds(), maximized: win.isMaximized() })); } catch {}
  });
}

Menu.setApplicationMenu(Menu.buildFromTemplate([
  { label: "File", submenu: [
    { label: "Open data folder", click: () => shell.openPath(dataDir()) },
    { type: "separator" },
    { role: "quit", label: "Exit" },
  ]},
  { label: "View", submenu: [
    { role: "reload" }, { type: "separator" },
    { role: "resetZoom" }, { role: "zoomIn" }, { role: "zoomOut" }, { type: "separator" },
    { role: "togglefullscreen" },
  ]},
]));

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on("second-instance", () => { if (win) { if (win.isMinimized()) win.restore(); win.focus(); } });
  app.whenReady().then(() => { createWindow(); startUpdates(); });
  app.on("window-all-closed", () => app.quit());
}
