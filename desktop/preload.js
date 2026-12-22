const { contextBridge, ipcRenderer } = require("electron");
contextBridge.exposeInMainWorld("desktop", {
  http: (method, url, body) => ipcRenderer.invoke("http", { method, url, body }),
  loadLegacy: () => ipcRenderer.invoke("legacy:load"),
  focus: () => ipcRenderer.send("win:focus"),
  version: ipcRenderer.sendSync("app:version"),
  onUpdate: (cb) => ipcRenderer.on("update:state", (_e, s) => cb(s)),
  updateState: () => ipcRenderer.invoke("update:state"),
  checkUpdate: () => ipcRenderer.send("update:check"),
  setTheme: (choice) => ipcRenderer.send("theme:set", choice),
  installUpdate: () => ipcRenderer.send("update:install"),
});
