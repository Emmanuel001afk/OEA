const { app, BrowserWindow, dialog, ipcMain, screen, shell } = require('electron');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { pathToFileURL } = require('node:url');
const { spawn } = require('node:child_process');
const { discoverApps, launchApp, launchQuickTool } = require('./host/apps.cjs');
const {
  DEFAULT_PREFERENCES,
  recordLaunch,
  sanitizePreferences,
  setAccent,
  toggleFavorite,
} = require('./shared/preferences.cjs');

const APP_ID = 'com.oea.desktop';

/**
 * What "play with subtitles" does, per platform.
 *
 * This is the desktop answer to VIP's subtitle feature: a film and the subtitle
 * file beside it, handed to the player the user already has. A player is opened
 * with the subtitle given explicitly, because not every player picks up a sidecar
 * whose name it does not recognise — and a subtitle the player never loads looks
 * exactly like a subtitle that does not work.
 *
 * `null` means "this platform has no way to pass a subtitle to a player", and the
 * caller says so instead of opening the film and pretending.
 */
const SUBTITLE_PLAYERS = {
  win32: ['vlc.exe', 'mpc-hc64.exe', 'mpc-hc.exe'],
  darwin: ['/Applications/VLC.app/Contents/MacOS/VLC'],
  linux: ['vlc', 'mpv', 'cvlc'],
};

const SUBTITLE_EXTENSIONS = ['srt', 'vtt', 'ass', 'ssa'];

const FILM_EXTENSIONS = ['mp4', 'm4v', 'mkv', 'webm', 'avi', 'mov', 'wmv', 'flv', 'mpg', 'mpeg', 'ts', 'm2ts', '3gp', 'ogv'];
const TRUSTED_RENDERER_URL = pathToFileURL(path.join(__dirname, 'index.html')).href;
let mainWindow = null;
let catalog = [];
let catalogWarning = '';
let catalogById = new Map();
let preferenceState = { ...DEFAULT_PREFERENCES };
const MAX_ICON_CACHE = 400;
const MAX_ICON_CONCURRENCY = 6;
let iconCache = new Map();
let iconInFlight = new Map();
let iconGeneration = 0;
let activeIconLoads = 0;
const iconLoadQueue = [];
let pendingSavePayload = null;
let saveFlushPromise = null;
let quittingAfterFlush = false;

app.setAppUserModelId(APP_ID);

function stateFile() {
  return path.join(app.getPath('userData'), 'desktop-state.json');
}

function loadPreferences() {
  try {
    const saved = JSON.parse(fs.readFileSync(stateFile(), 'utf8'));
    return sanitizePreferences(saved);
  } catch {
    return { ...DEFAULT_PREFERENCES };
  }
}

async function flushPreferences() {
  if (saveFlushPromise) return saveFlushPromise;
  saveFlushPromise = (async () => {
    while (pendingSavePayload !== null) {
      const payload = pendingSavePayload;
      pendingSavePayload = null;
      const destination = stateFile();
      const temporary = `${destination}.${process.pid}.${Date.now()}.tmp`;
      try {
        await fs.promises.mkdir(path.dirname(destination), { recursive: true });
        await fs.promises.writeFile(temporary, payload, { encoding: 'utf8', mode: 0o600 });
        await fs.promises.rename(temporary, destination);
      } catch (error) {
        try { await fs.promises.rm(temporary, { force: true }); } catch {}
        console.error('Could not save OEA Desktop preferences:', error.message);
      }
    }
  })().finally(() => {
    saveFlushPromise = null;
  });
  return saveFlushPromise;
}

function savePreferences(next) {
  preferenceState = sanitizePreferences(next);
  pendingSavePayload = JSON.stringify(preferenceState, null, 2);
  flushPreferences();
  return preferenceState;
}

function cacheIcon(id, dataUrl) {
  if (iconCache.has(id)) iconCache.delete(id);
  iconCache.set(id, dataUrl);
  while (iconCache.size > MAX_ICON_CACHE) {
    const oldest = iconCache.keys().next().value;
    iconCache.delete(oldest);
  }
}

function pumpIconQueue() {
  while (activeIconLoads < MAX_ICON_CONCURRENCY && iconLoadQueue.length > 0) {
    const job = iconLoadQueue.shift();
    activeIconLoads += 1;
    job().finally(() => {
      activeIconLoads -= 1;
      pumpIconQueue();
    });
  }
}

async function refreshCatalog() {
  try {
    const result = await discoverApps();
    catalog = result.apps;
    catalogWarning = result.warning || '';
    catalogById = new Map(catalog.map((item) => [item.id, item]));
    iconGeneration += 1;
    iconCache = new Map();
    iconInFlight = new Map();
  } catch (error) {
    catalog = [];
    catalogById.clear();
    catalogWarning = `Could not read this PC's app catalog: ${error.message}`;
  }
  return catalog;
}

/**
 * The names a platform uses for its own things.
 *
 * "Windows apps ready" on a Mac is the kind of sentence that makes an app feel
 * like it was never finished. Every word the surface prints about the host comes
 * from here.
 */
function hostWords(platform = process.platform) {
  if (platform === 'darwin') {
    return {
      platform: 'macOS',
      catalogLabel: 'Applications',
      catalogReady: 'Mac apps ready',
      catalogEmpty: 'No running applications were found. Open an app once, then refresh.',
      sourceOfApps: 'the Applications this Mac can open',
      toolsLabel: 'System tools',
      settingsTool: 'System Settings',
      fileTool: 'Finder',
      terminalTool: 'Terminal',
      monitorTool: 'Activity Monitor',
    };
  }
  if (platform === 'win32') {
    return {
      platform: 'Windows',
      catalogLabel: 'Windows apps',
      catalogReady: 'Windows apps ready',
      catalogEmpty: 'No Start Menu shortcuts were found. Install apps or add shortcuts, then refresh.',
      sourceOfApps: 'this PC’s Start Menu and desktop shortcuts',
      toolsLabel: 'Windows tools',
      settingsTool: 'Settings',
      fileTool: 'File Explorer',
      terminalTool: 'Terminal',
      monitorTool: 'Task Manager',
    };
  }
  return {
    platform: 'Linux',
    catalogLabel: 'Applications',
    catalogReady: 'Applications ready',
    catalogEmpty: 'No .desktop launchers were found. Install an app or add a launcher, then refresh.',
    sourceOfApps: 'this desktop’s .desktop launchers',
    toolsLabel: 'System tools',
    settingsTool: 'System Settings',
    fileTool: 'Files',
    terminalTool: 'Terminal',
    monitorTool: 'System Monitor',
  };
}

function hostInformation() {
  const platformNames = { win32: 'Windows', darwin: 'macOS', linux: 'Linux' };
  const words = hostWords();
  return {
    os: platformNames[process.platform] || process.platform,
    computer: os.hostname(),
    // A catalog is native when this build can read the platform's own launchers,
    // which is now every platform OEA Desktop packages for.
    nativeCatalog: ['win32', 'darwin', 'linux'].includes(process.platform),
    appCount: catalog.length,
    warning: catalogWarning,
    words,
    canPlaySubtitles: Boolean(SUBTITLE_PLAYERS[process.platform]),
  };
}

/**
 * Starts a program, telling "it is not installed" apart from "it failed".
 *
 * `spawn` reports both as an error event, and the difference matters: a player
 * that is not installed should be skipped so the next one is tried, while a player
 * that is installed and refuses is the answer to report.
 */
function launchDetachedChecked(command, args) {
  return new Promise((resolve) => {
    let settled = false;
    const child = spawn(command, args, { detached: true, stdio: 'ignore', windowsHide: true, shell: false });
    child.once('error', (error) => {
      if (settled) return;
      settled = true;
      resolve({ ok: false, reason: error.code === 'ENOENT' ? 'missing' : 'failed', error: error.message });
    });
    child.once('spawn', () => {
      if (settled) return;
      settled = true;
      child.unref();
      resolve({ ok: true });
    });
  });
}

function isTrustedSender(event) {
  return event.senderFrame?.url === TRUSTED_RENDERER_URL;
}

function registerIpc() {
  const trusted = (event) => {
    if (!isTrustedSender(event)) throw new Error('Untrusted OEA Desktop IPC sender.');
  };

  ipcMain.handle('oea:get-bootstrap', async (event) => {
    trusted(event);
    if (!catalog.length && !catalogWarning) await refreshCatalog();
    return {
      version: app.getVersion(),
      host: hostInformation(),
      apps: catalog,
      preferences: preferenceState,
    };
  });

  ipcMain.handle('oea:refresh-apps', async (event) => {
    trusted(event);
    await refreshCatalog();
    return { apps: catalog, host: hostInformation() };
  });

  ipcMain.handle('oea:get-icon', async (event, id) => {
    trusted(event);
    if (typeof id !== 'string' || id.length > 240) return '';
    const item = catalogById.get(id);
    if (!item || !item.path) return '';
    if (iconCache.has(id)) {
      const hit = iconCache.get(id);
      cacheIcon(id, hit);
      return hit;
    }
    const existing = iconInFlight.get(id);
    if (existing) return existing;
    const generation = iconGeneration;
    const request = new Promise((resolve) => {
      iconLoadQueue.push(async () => {
        if (generation !== iconGeneration) {
          resolve('');
          return;
        }
        try {
          const image = await app.getFileIcon(item.path, { size: 'large' });
          const dataUrl = image.isEmpty() ? '' : image.toDataURL();
          if (generation === iconGeneration) cacheIcon(id, dataUrl);
          resolve(dataUrl);
        } catch {
          if (generation === iconGeneration) cacheIcon(id, '');
          resolve('');
        }
      });
      pumpIconQueue();
    }).finally(() => {
      if (iconInFlight.get(id) === request) iconInFlight.delete(id);
    });
    iconInFlight.set(id, request);
    return request;
  });

  ipcMain.handle('oea:launch-app', async (event, id) => {
    trusted(event);
    if (typeof id !== 'string' || id.length > 240) return { ok: false, error: 'Invalid app selection.' };
    const item = catalogById.get(id);
    if (!item) return { ok: false, error: 'This app is no longer available. Refresh the list and try again.' };
    const result = await launchApp(item, shell, process.platform);
    if (result.ok) savePreferences(recordLaunch(preferenceState, id));
    return { ...result, preferences: preferenceState };
  });

  ipcMain.handle('oea:toggle-favorite', (event, id) => {
    trusted(event);
    if (typeof id !== 'string' || !catalogById.has(id)) return preferenceState;
    return savePreferences(toggleFavorite(preferenceState, id));
  });

  ipcMain.handle('oea:set-accent', (event, accent) => {
    trusted(event);
    return savePreferences(setAccent(preferenceState, accent));
  });

  ipcMain.handle('oea:launch-quick-tool', async (event, id) => {
    trusted(event);
    return launchQuickTool(id, shell, process.platform);
  });

  /**
   * Finds the subtitle files that belong to a clip, beside it.
   *
   * The same rule VIP uses on the phone: same folder, and a folder called `Subs`,
   * `Subtitles` or `Captions` one level down — matched by the part of the name the
   * clip and the subtitle share, so `Movie (2024).fr.srt` belongs to
   * `Movie (2024).mkv` and `Other Film.srt` does not.
   */
  /**
   * Asks the desktop for a folder, in the desktop's own dialog.
   *
   * Typing a path into a text box is not how anyone finds their films, and the
   * dialog is the one part of a file browser the user already knows.
   */
  ipcMain.handle('oea:choose-folder', async (event) => {
    trusted(event);
    const window = BrowserWindow.fromWebContents(event.sender);
    const options = {
      title: 'Choose a folder of films',
      buttonLabel: 'Use this folder',
      properties: ['openDirectory'],
    };
    const result = window
      ? await dialog.showOpenDialog(window, options)
      : await dialog.showOpenDialog(options);
    if (result.canceled || !result.filePaths.length) return { ok: false, canceled: true };
    return { ok: true, folder: result.filePaths[0] };
  });

  ipcMain.handle('oea:find-subtitles', async (event, folder) => {
    trusted(event);
    if (typeof folder !== 'string' || !folder || folder.length > 4096) return { ok: false, error: 'Invalid folder.' };
    const found = [];
    const read = async (directory) => {
      try {
        const entries = await fs.promises.readdir(directory, { withFileTypes: true });
        for (const entry of entries) {
          if (entry.isFile() && SUBTITLE_EXTENSIONS.some((ext) => entry.name.toLocaleLowerCase().endsWith(`.${ext}`))) {
            found.push(path.join(directory, entry.name));
          }
        }
      } catch {
        // A folder that cannot be read is not an error worth a dialog; the list
        // simply has nothing from it.
      }
    };
    await read(folder);
    for (const nested of ['Subs', 'Subtitles', 'Captions', 'subs', 'subtitles']) {
      await read(path.join(folder, nested));
    }
    // Films too: the page pairs them with the subtitles, and pairing is a rule
    // that belongs in one tested place, not in two.
    const films = [];
    try {
      const entries = await fs.promises.readdir(folder, { withFileTypes: true });
      for (const entry of entries) {
        if (entry.isFile() && FILM_EXTENSIONS.some((ext) => entry.name.toLocaleLowerCase().endsWith(`.${ext}`))) {
          films.push(path.join(folder, entry.name));
        }
      }
    } catch {
      // Already reported by the subtitle read above when the folder is unreadable.
    }
    return { ok: true, subtitles: found.slice(0, 200), films: films.sort().slice(0, 500) };
  });

  /**
   * Opens a film in a real player with a subtitle given explicitly.
   *
   * Not `shell.openPath` on the video: that uses the default app, which may or may
   * not load the sidecar. A player that is known to take `--sub-file` is asked
   * directly; when none is installed the answer says so rather than opening the
   * film and leaving the user to wonder why there are no words.
   */
  ipcMain.handle('oea:play-with-subtitle', async (event, request) => {
    trusted(event);
    if (!request || typeof request.video !== 'string' || typeof request.subtitle !== 'string') {
      return { ok: false, error: 'A film and a subtitle are both needed.' };
    }
    const candidates = SUBTITLE_PLAYERS[process.platform] || [];
    if (!candidates.length) {
      return { ok: false, error: `${hostWords().platform} has no supported way to open a film with a subtitle from OEA.` };
    }
    for (const player of candidates) {
      const result = await launchDetachedChecked(player, ['--sub-file=' + request.subtitle, request.video]);
      if (result.ok) return { ok: true, player };
      if (result.reason === 'missing') continue;
      return { ok: false, error: result.error };
    }
    return {
      ok: false,
      error: `No player that accepts a subtitle was found (looked for ${candidates.join(', ')}). Install VLC, or open the film normally and pick the subtitle inside it.`,
    };
  });

  ipcMain.handle('oea:window-action', (event, action) => {
    trusted(event);
    if (!mainWindow) return false;
    if (action === 'minimize') mainWindow.minimize();
    else if (action === 'toggle-maximize') {
      if (mainWindow.isMaximized()) mainWindow.unmaximize();
      else mainWindow.maximize();
    } else if (action === 'close') mainWindow.close();
    else return false;
    return true;
  });
}

function createWindow() {
  const { width: workWidth, height: workHeight } = screen.getPrimaryDisplay().workAreaSize;
  const width = Math.min(1440, Math.max(320, workWidth - 48));
  const height = Math.min(920, Math.max(320, workHeight - 48));

  mainWindow = new BrowserWindow({
    width,
    height,
    minWidth: Math.min(960, width),
    minHeight: Math.min(640, height),
    center: true,
    frame: false,
    show: false,
    autoHideMenuBar: true,
    backgroundColor: '#071014',
    title: 'OEA Desktop',
    webPreferences: {
      preload: path.join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  mainWindow.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  mainWindow.webContents.on('will-navigate', (event, target) => {
    if (target !== TRUSTED_RENDERER_URL) event.preventDefault();
  });
  mainWindow.once('ready-to-show', () => mainWindow.show());
  mainWindow.on('closed', () => { mainWindow = null; });
  mainWindow.loadFile(path.join(__dirname, 'index.html'));
}

app.whenReady().then(() => {
  preferenceState = loadPreferences();
  registerIpc();
  createWindow();
  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

app.on('before-quit', (event) => {
  if (quittingAfterFlush || (!saveFlushPromise && pendingSavePayload === null)) return;
  event.preventDefault();
  quittingAfterFlush = true;
  flushPreferences().finally(() => app.quit());
});

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit();
});
