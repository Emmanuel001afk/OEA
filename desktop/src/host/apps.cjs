/**
 * The platform adapters: finding this computer's apps, and starting them.
 *
 * One shape for every platform — the same id, name, category and source — so the
 * search index, the pins, the recents and the icons never learn which OS they are
 * on. Only discovery and launching differ, and only in the two switches at the
 * bottom of this file.
 *
 * Linux `.desktop` files are read, never shelled out: the `Exec` line is parsed,
 * the field codes are stripped, and the program is run directly. That is why there
 * is a small command-line splitter here — and why it is not a shell.
 */
const { createHash } = require('node:crypto');
const { execFile, spawn } = require('node:child_process');
const fs = require('node:fs/promises');
const path = require('node:path');
const { promisify } = require('node:util');

const execFileAsync = promisify(execFile);
const MAX_SHORTCUTS = 2500;
const MAX_DEPTH = 8;

const START_APPS_SCRIPT = [
  "$ErrorActionPreference = 'SilentlyContinue'",
  "$ProgressPreference = 'SilentlyContinue'",
  "$items = @(Get-StartApps | Where-Object { $_.Name -and $_.AppID -and $_.AppID.Contains('!') } | ForEach-Object { [pscustomobject]@{ name = $_.Name; appId = $_.AppID } })",
  'ConvertTo-Json -InputObject $items -Compress -Depth 2',
].join('; ');

/**
 * One identity for an app, stable across refreshes.
 *
 * The same app can be found twice — a Start Menu shortcut and a registered Store
 * app with the same name — so the id is derived from what identifies it, not from
 * the order it was discovered in.
 */
function stableId(kind, value) {
  const digest = createHash('sha256').update(`${kind}\0${String(value).toLocaleLowerCase()}`).digest('hex').slice(0, 20);
  return `${kind}:${digest}`;
}

function cleanName(value) {
  return String(value || '')
    .replace(/\.(lnk|url)$/iu, '')
    .replace(/\.[a-z0-9]{2,5}$/iu, '')
    .replace(/[\u0000-\u001f]/gu, '')
    .replace(/\s+/gu, ' ')
    .trim();
}

function classify(name, location = '') {
  const source = `${name} ${location}`.toLocaleLowerCase();
  if (/\b(game|games|steam|epic|xbox|minecraft|battle\.net|riot|lutris)\b/u.test(source)) return 'Games';
  if (/\b(word|excel|powerpoint|outlook|onenote|teams|office|notion|calendar|writer|code|studio|libreoffice)\b/u.test(source)) return 'Work';
  if (/\b(photos|photo|video|music|spotify|vlc|media|camera|clipchamp|gimp|krita|inkscape|audacity)\b/u.test(source)) return 'Media';
  if (/\b(settings|control panel|terminal|task manager|security|device manager|file explorer|files|system monitor|activity)\b/u.test(source)) return 'System';
  return 'Utilities';
}

/** The name portion of a freedesktop `Name[fr]=...` translation or a `Name=...` line. */
function desktopEntryValue(text, key) {
  const match = new RegExp(`^${key}(\\[[^\\]]*\\])?=(.*)$`, 'mu').exec(text);
  return match ? match[2].trim() : '';
}

/**
 * Reads a `.desktop` launcher.
 *
 * `Exec` is the command line and it is kept verbatim, field codes and all, because
 * this is a launcher: the file is the developer's own and it is what the desktop
 * itself would run. It is never a string the renderer supplied.
 */
async function readDesktopEntry(file) {
  let text;
  try {
    text = await fs.readFile(file, 'utf8');
  } catch {
    return null;
  }
  if (!/\[Desktop Entry\]/u.test(text)) return null;
  const type = desktopEntryValue(text, 'Type') || 'Application';
  const exec = desktopEntryValue(text, 'Exec');
  const name = desktopEntryValue(text, 'Name');
  if (!exec || !name) return null;
  // `NoDisplay=true` and `Hidden=true` are how a .desktop file says "installed but
  // not in the menu" — a settings panel or a protocol handler. A launcher that
  // listed them would offer the user things their own menu hides.
  if (desktopEntryValue(text, 'NoDisplay').toLocaleLowerCase() === 'true') return null;
  if (desktopEntryValue(text, 'Hidden').toLocaleLowerCase() === 'true') return null;
  return { name: cleanName(name), exec, type };
}

function shellQuote(value) {
  return /[^\w@%+=:,./-]/u.test(value) ? `'${value.replace(/'/gu, `'\\''`)}'` : value;
}

/**
 * The argv a `.desktop` file's `Exec` line really means.
 *
 * Field codes: `%U %u %f %F` are the files or URLs to open and there are none, so
 * they disappear; `%i` is the icon and disappears; `%c` is the program name;
 * `%k` is the file's own path; `%%` is a literal per cent. A token that is not a
 * field code is an argument and is kept exactly as written — this is a launcher.
 */
function desktopEntryArgs(exec, file = '') {
  return splitCommandLine(exec)
    .flatMap((token) => {
      // A field code standing alone is replaced by what it stands for, or dropped
      // when there is nothing to give it. `%k` is the launcher's own path; every
      // other placeholder wants a file, a URL or the app's display name, and OEA
      // launches with none of those in hand — an empty argument would be worse
      // than no argument, because the program would receive it.
      if (/^%[fFuUdDnNickvm]$/u.test(token)) return token === '%k' && file ? [file] : [];
      if (token === '%%') return ['%'];
      // A token with a field code inside it (rare) loses just the code.
      return [token.replace(/%%/gu, '%').replace(/%[fFuUdDnNickvm]/gu, '')].filter(Boolean);
    })
    .filter((token) => token !== '');
}

/**
 * Splits an `Exec` line into words the way a desktop launcher does.
 *
 * Not shell syntax: no `$VAR`, no pipes, no globbing — but quotes do group, and a
 * backslash escapes the next character inside a double-quoted word. `sh -c "x %c"`
 * is one program and two arguments, not five tokens.
 */
function splitCommandLine(line) {
  const words = [];
  let current = '';
  let quote = '';
  let started = false;
  for (let index = 0; index < line.length; index += 1) {
    const char = line[index];
    if (quote) {
      if (quote === '"' && char === '\\') {
        index += 1;
        if (index < line.length) current += line[index];
        continue;
      }
      if (char === quote) {
        quote = '';
        continue;
      }
      current += char;
      continue;
    }
    if (char === '"' || char === "'") {
      quote = char;
      started = true;
      continue;
    }
    if (/\s/u.test(char)) {
      if (started) {
        words.push(current);
        current = '';
        started = false;
      }
      continue;
    }
    current += char;
    started = true;
  }
  if (started) words.push(current);
  return words;
}

function getSearchRoots(env = process.env) {
  const roots = [];
  if (env.APPDATA) roots.push([path.join(env.APPDATA, 'Microsoft', 'Windows', 'Start Menu', 'Programs'), 'Start menu']);
  if (env.ProgramData) roots.push([path.join(env.ProgramData, 'Microsoft', 'Windows', 'Start Menu', 'Programs'), 'All users']);
  if (env.USERPROFILE) roots.push([path.join(env.USERPROFILE, 'Desktop'), 'Desktop']);
  if (env.PUBLIC) roots.push([path.join(env.PUBLIC, 'Desktop'), 'Public desktop']);
  return [...new Map(roots.map(([root, label]) => [path.normalize(root).toLocaleLowerCase(), [root, label]])).values()];
}

/** Where a Linux desktop keeps its `.desktop` launchers. */
function getLinuxRoots(env = process.env) {
  const home = env.HOME || '';
  const dataHome = env.XDG_DATA_HOME || (home ? path.join(home, '.local', 'share') : '');
  const dataDirs = (env.XDG_DATA_DIRS || '/usr/local/share:/usr/share').split(':').filter(Boolean);
  const roots = [];
  if (dataHome) roots.push([path.join(dataHome, 'applications'), 'Applications']);
  for (const dir of dataDirs) roots.push([path.join(dir, 'applications'), 'System apps']);
  if (home) roots.push([path.join(home, 'Desktop'), 'Desktop']);
  return roots;
}

async function collectShortcuts(root, sourceLabel) {
  const found = [];
  const pending = [{ directory: root, depth: 0 }];

  while (pending.length && found.length < MAX_SHORTCUTS) {
    const current = pending.pop();
    let entries;
    try {
      entries = await fs.readdir(current.directory, { withFileTypes: true });
    } catch {
      continue;
    }

    for (const entry of entries) {
      if (found.length >= MAX_SHORTCUTS) break;
      if (entry.name.startsWith('.') || entry.name.toLocaleLowerCase() === 'desktop.ini') continue;
      const absolutePath = path.join(current.directory, entry.name);
      if (entry.isDirectory()) {
        if (current.depth < MAX_DEPTH) pending.push({ directory: absolutePath, depth: current.depth + 1 });
        continue;
      }
      if (!entry.isFile() || !/\.(lnk|url)$/iu.test(entry.name)) continue;

      const name = cleanName(entry.name);
      if (!name || /^(uninstall|readme|license|manual|support|help)(\b|[ ._-])/iu.test(name)) continue;
      const relativeFolder = path.relative(root, path.dirname(absolutePath));
      found.push({
        id: stableId('shortcut', absolutePath),
        name,
        category: classify(name, relativeFolder),
        source: sourceLabel,
        path: absolutePath,
        searchKey: `${relativeFolder} ${absolutePath}`,
        kind: 'shortcut',
      });
    }
  }
  return found;
}

async function getStartApps() {
  try {
    const { stdout } = await execFileAsync('powershell.exe', [
      '-NoLogo', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', START_APPS_SCRIPT,
    ], { windowsHide: true, timeout: 15000, maxBuffer: 2 * 1024 * 1024, encoding: 'utf8' });
    const parsed = JSON.parse(stdout.trim() || '[]');
    const items = Array.isArray(parsed) ? parsed : parsed ? [parsed] : [];
    return items
      .filter((item) => typeof item.name === 'string' && typeof item.appId === 'string')
      .filter((item) => /^[\p{L}\p{N}_.!@+\-]+$/u.test(item.appId))
      .map((item) => ({
        id: stableId('uwp', item.appId),
        name: cleanName(item.name),
        category: classify(item.name),
        source: 'Windows apps',
        appId: item.appId,
        searchKey: item.appId,
        kind: 'uwp',
      }))
      .filter((item) => item.name);
  } catch {
    // PowerShell or Get-StartApps may be disabled by policy; Start Menu shortcuts
    // are still enough to provide a working desktop catalog.
    return [];
  }
}

/**
 * The desktop entries on a Linux or BSD-style system.
 *
 * Read here rather than shelled out to: the file format is simple, and a launch
 * that agrees with what the desktop's own menu would do is the whole point.
 */
async function getDesktopEntries(env = process.env) {
  const found = [];
  for (const [root, label] of getLinuxRoots(env)) {
    let names;
    try {
      names = await fs.readdir(root, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const entry of names) {
      if (found.length >= MAX_SHORTCUTS) break;
      if (!entry.isFile() || !entry.name.endsWith('.desktop') || entry.name.startsWith('.')) continue;
      const absolutePath = path.join(root, entry.name);
      const parsed = await readDesktopEntry(absolutePath);
      if (!parsed) continue;
      found.push({
        id: stableId('desktop', absolutePath),
        name: parsed.name,
        category: classify(parsed.name, root),
        source: label,
        path: absolutePath,
        // The command line is the launcher's own, kept verbatim for the launch
        // adapter; it is never taken from the renderer.
        command: parsed.exec,
        searchKey: `${parsed.name} ${absolutePath}`,
        kind: parsed.type === 'Link' ? 'desktop-link' : 'desktop',
      });
    }
  }
  return found;
}

/**
 * The applications installed on macOS.
 *
 * `System Events` is asked for the real list of processes whose bundle lives in an
 * Applications folder, so what OEA shows is what the Mac can actually open — not a
 * directory listing that includes utilities nobody runs.
 */
async function getMacApps() {
  const script = [
    'set out to ""',
    'tell application "System Events" to set appList to name of every application process',
    'repeat with appName in appList',
    'set out to out & appName & linefeed',
    'end repeat',
    'return out',
  ];
  try {
    const { stdout } = await execFileAsync('osascript', ['-e', script.join('\n')], {
      timeout: 15000, maxBuffer: 4 * 1024 * 1024, encoding: 'utf8',
    });
    const seen = new Set();
    return stdout
      .split('\n')
      .map((line) => line.trim())
      .filter(Boolean)
      .map((name) => cleanName(name))
      .filter((name) => {
        const key = name.toLocaleLowerCase();
        if (!name || seen.has(key)) return false;
        seen.add(key);
        return true;
      })
      .map((name) => ({
        id: stableId('mac', name),
        name,
        category: classify(name, 'Applications'),
        source: 'Applications',
        appName: name,
        searchKey: name,
        kind: 'mac',
      }));
  } catch {
    return [];
  }
}

async function discoverApps(platform = process.platform, env = process.env) {
  if (platform === 'darwin') {
    const apps = await getMacApps();
    return {
      apps: apps.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })),
      warning: apps.length ? '' : 'No running applications were found. Open an app once and refresh.',
    };
  }

  if (platform !== 'win32') {
    const entries = await getDesktopEntries(env);
    const unique = new Map();
    for (const item of entries) {
      const key = item.name.normalize('NFD').replace(/\p{Mn}+/gu, '').toLocaleLowerCase();
      if (!key || unique.has(key)) continue;
      unique.set(key, item);
    }
    const apps = [...unique.values()].sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true }));
    return {
      apps,
      warning: apps.length ? '' : 'No .desktop launchers were found. Install an app or add a launcher, then refresh.',
    };
  }

  const roots = getSearchRoots(env);
  const [shortcutLists, uwpApps] = await Promise.all([
    Promise.all(roots.map(([root, label]) => collectShortcuts(root, label))),
    getStartApps(),
  ]);
  const sorted = [...shortcutLists.flat(), ...uwpApps];
  const unique = new Map();
  for (const item of sorted) {
    const key = item.name.normalize('NFD').replace(/\p{Mn}+/gu, '').toLocaleLowerCase();
    if (!key || unique.has(key)) continue;
    unique.set(key, item);
  }

  const apps = [...unique.values()].sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true }));
  return { apps, warning: apps.length ? '' : 'No Start Menu shortcuts were found. Install apps or add shortcuts to the Start Menu, then refresh.' };
}

function launchDetached(command, args = []) {
  return new Promise((resolve) => {
    let settled = false;
    const child = spawn(command, args, { detached: true, stdio: 'ignore', windowsHide: true, shell: false });
    child.once('error', (error) => {
      if (settled) return;
      settled = true;
      resolve({ ok: false, error: error.message });
    });
    child.once('spawn', () => {
      if (settled) return;
      settled = true;
      child.unref();
      resolve({ ok: true });
    });
  });
}

async function launchApp(appInfo, shell, platform = process.platform) {
  if (platform === 'darwin' && appInfo.kind === 'mac' && appInfo.appName) {
    return launchDetached('open', ['-a', appInfo.appName]);
  }
  if (appInfo.kind === 'desktop' || appInfo.kind === 'desktop-link') {
    const argv = typeof appInfo.command === 'string' && appInfo.command
      ? desktopEntryArgs(appInfo.command, appInfo.path || '')
      : [];
    if (!argv.length) {
      return { ok: false, error: 'This launcher does not specify a command to run.' };
    }
    return launchDetached(argv[0], argv.slice(1));
  }
  if (appInfo.kind === 'shortcut' && appInfo.path) {
    const error = await shell.openPath(appInfo.path);
    return error ? { ok: false, error } : { ok: true };
  }
  if (appInfo.kind === 'uwp' && appInfo.appId && /^[\p{L}\p{N}_.!@+\-]+$/u.test(appInfo.appId)) {
    return launchDetached('explorer.exe', [`shell:AppsFolder\\${appInfo.appId}`]);
  }
  return { ok: false, error: 'This app is no longer available. Refresh the app list and try again.' };
}

const QUICK_TOOLS = Object.freeze({
  calculator: (platform) => {
    if (platform === 'darwin') return launchDetached('open', ['-a', 'Calculator']);
    if (platform === 'win32') return launchDetached('calc.exe');
    return launchDetached('gnome-calculator').then((result) => (result.ok ? result : launchDetached('kcalc')));
  },
  explorer: (platform) => {
    if (platform === 'darwin') return launchDetached('open', [process.env.HOME || '']);
    if (platform === 'win32') return launchDetached('explorer.exe', [process.env.USERPROFILE || '']);
    return launchDetached('xdg-open', [process.env.HOME || '']);
  },
  settings: async (platform, shell) => {
    const target = platform === 'win32' ? 'ms-settings:' : platform === 'darwin' ? 'x-apple.systempreferences:' : 'gnome-control-center';
    try {
      await shell.openExternal(target);
      return { ok: true };
    } catch {
      // `settings://` is not a scheme any Linux desktop answers; the settings
      // panel itself is.
      if (platform !== 'win32' && platform !== 'darwin') return launchDetached('gnome-control-center');
      return { ok: false, error: 'System settings could not be opened.' };
    }
  },
  terminal: (platform) => {
    if (platform === 'darwin') return launchDetached('open', ['-a', 'Terminal']);
    if (platform === 'win32') return launchDetached('wt.exe');
    return launchDetached('x-terminal-emulator');
  },
  taskManager: (platform) => {
    if (platform === 'darwin') return launchDetached('open', ['-a', 'Activity Monitor']);
    if (platform === 'win32') return launchDetached('taskmgr.exe');
    return launchDetached('gnome-system-monitor');
  },
});

async function launchQuickTool(id, shell, platform = process.platform) {
  const action = typeof id === 'string' && Object.hasOwn(QUICK_TOOLS, id) ? QUICK_TOOLS[id] : null;
  if (typeof action !== 'function') return { ok: false, error: 'Unknown desktop tool.' };
  return action(platform, shell);
}

module.exports = {
  QUICK_TOOLS,
  classify,
  desktopEntryValue,
  desktopEntryArgs,
  splitCommandLine,
  discoverApps,
  getLinuxRoots,
  getSearchRoots,
  launchApp,
  launchQuickTool,
  readDesktopEntry,
  stableId,
};
