# OEA Desktop

OEA Desktop is the native desktop app of OEA's launcher, for **Windows, macOS and
Linux**. It runs directly on the host OS — there is no Android emulator, no
Android SDK and no APK in this app. The Electron main process is the OS adapter;
the isolated renderer is the OEA surface.

## What it does

- Finds the apps this computer can actually launch:
  - **Windows** — Start Menu and desktop `.lnk` / `.url` shortcuts, and registered
    Store apps.
  - **Linux** — every `.desktop` launcher in `$XDG_DATA_HOME`, `$XDG_DATA_DIRS`
    and `~/Desktop`.
  - **macOS** — the applications System Events can see, i.e. what Launchpad shows.
- Opens apps the way the desktop itself would, without executing a command
  assembled from renderer-supplied text.
- Provides OEA-style app search, category filters, pins, recent launches, a
  desktop-friendly home view and accent themes.
- Opens the platform's own Calculator, File Manager, Settings, Terminal and Task
  Manager / Activity Monitor / System Monitor.
- Opens a film with the subtitle that belongs to it (see below).
- Saves pins, recent apps and appearance settings locally in the current user's
  profile, in a `0600` JSON file under Electron's `userData` directory.

The catalogue search ranking is a JavaScript port of the Android drawer's
`OeaSearchIndex` behavior (accent-insensitive normalization, prefix/word/initial
matches, package/app-id fallback and recency tie-breaking). Host discovery and
launching live behind separate platform adapters in `src/host/apps.cjs`.
Android-only features such as SIM, Telecom, phone widgets, the Android Home role,
Camera, EMAGE and the Android games are not represented as fake desktop features.

## Films and subtitles

Choose a folder of films from the Films page. OEA reads the subtitle files beside
them (`.srt`, `.vtt`, `.ass`, `.ssa`, including a `Subs` / `Subtitles` /
`Captions` folder one level down), pairs each subtitle with the film whose name it
shares — the longest shared name wins, so a sequel or a trailer does not steal a
subtitle — and opens the pair in a player that can draw it:
`vlc --sub-file=<subtitle> <film>`, Media Player Classic on Windows.

If no known player is installed, the app says so instead of opening the film
without subtitles. A subtitle file whose name does not state a language reports no
language rather than guessing. OEA does not decode video and does not write
subtitles on the desktop — VIP writes them on the phone, and this page opens what
is already on disk.

## Development

Requires Node.js 22.12 or newer and npm.

```bash
cd desktop
npm ci
npm start        # the real app, with the native catalog
npm test         # 32 tests, including the page run in a DOM and clicked through
```

Opening `desktop/src/index.html` in a browser gives the same window with a sample
catalog and a banner: nothing in the preview pretends to launch your apps.

`npm test` covers the platform adapters (`.desktop` `Exec` parsing, `Name`/`Exec`
reading, XDG roots, Windows roots from a supplied environment, quick-tool
dispatch), the search index, the preference store, the subtitle matcher, and the
renderer itself — `test/render.test.cjs` loads `index.html` into jsdom, runs the
real scripts, clicks every page, chooses a film folder and clicks a subtitle. A
render function that throws or a page that draws nothing fails the build.

## Build

All three targets are built by electron-builder:

```bash
npm run dist:win     # OEA-Desktop-x64-<version>.exe (installer) + ...-Portable-....exe
npm run dist:linux   # ....AppImage + ....deb
npm run dist:mac     # ....dmg + ....zip (universal: Apple silicon and Intel)
```

Artifacts land in `../dist/desktop-installer`. The Windows build is unsigned, so
SmartScreen shows its normal first-run warning until a signing certificate is
configured; macOS builds are un-notarised, so Gatekeeper needs *Right-click →
Open* the first time. A portable `.exe` runs straight from the file or a USB
stick; the installer can add Start Menu and desktop shortcuts.

There is no `.exe` that contains the Android app: the desktop build is its own
front end, sharing OEA's search ranking, preference model and visual language. See
[`../docs/oea-desktop.md`](../docs/oea-desktop.md) for the size/weight trade-off
against Tauri and .NET, and the same table of what each platform really does.

The `OEA Desktop` GitHub Actions workflow runs the tests on Linux and then
packages Windows, Linux and macOS in three parallel jobs, uploading the
`oea-desktop-windows`, `oea-desktop-linux` and `oea-desktop-macos` artifacts. The
hosted runners are also the supported build path when Electron's release-asset
download host is unavailable on a local machine.

## Security boundaries

The BrowserWindow enables context isolation and sandboxing and disables Node
integration. Only narrow preload methods are exposed. The main process stores
discovered app IDs and paths, validates each launch against that in-memory
catalog, and ignores arbitrary command strings from the renderer: the renderer
sends an id, never a command line. Linux `Exec` lines are parsed, not shelled out
— no `$VAR`, no pipes, no globbing. User preferences are bounded and written under
Electron's per-user `userData` directory.
