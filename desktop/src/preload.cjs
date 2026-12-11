const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('oea', Object.freeze({
  getBootstrap: () => ipcRenderer.invoke('oea:get-bootstrap'),
  refreshApps: () => ipcRenderer.invoke('oea:refresh-apps'),
  getIcon: (id) => ipcRenderer.invoke('oea:get-icon', id),
  launchApp: (id) => ipcRenderer.invoke('oea:launch-app', id),
  toggleFavorite: (id) => ipcRenderer.invoke('oea:toggle-favorite', id),
  setAccent: (accent) => ipcRenderer.invoke('oea:set-accent', accent),
  launchQuickTool: (id) => ipcRenderer.invoke('oea:launch-quick-tool', id),
  windowAction: (action) => ipcRenderer.invoke('oea:window-action', action),
  // VIP's subtitle feature, on the desktop: a film, a subtitle file found beside
  // it, and a real player asked to show both. Only the folder and the two paths
  // cross this bridge — never a command line.
  chooseFolder: () => ipcRenderer.invoke('oea:choose-folder'),
  findSubtitles: (folder) => ipcRenderer.invoke('oea:find-subtitles', folder),
  playWithSubtitle: (request) => ipcRenderer.invoke('oea:play-with-subtitle', request),
}));
