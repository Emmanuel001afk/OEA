# OEA Desktop: a native launcher for Windows, macOS and Linux

OEA Desktop is the desktop build of OEA's launcher experience. It runs directly
on the desktop — Windows 10/11 x64, macOS, and Linux — and does **not** start
Android, an emulator or Waydroid. The Android app remains the Android launcher;
the desktop build maps the same launcher ideas — catalog, ranked search, pinned
apps, recent launches, categories and themes — onto the APIs each desktop
actually has.

## The `.exe` question, answered plainly

An `.exe` that is "a replica of OEA" can be built, and this repository builds it.
It is not the Android app packaged in a wrapper; it is a second front end that
speaks desktop, sharing OEA's search ranking, preferences model and visual
language.

What `npm run dist:win` produces:

| Output | File | What it is |
| --- | --- | --- |
| Installer | `OEA-Desktop-x64-0.1.0.exe` | NSIS setup: per-user install, desktop and Start Menu shortcuts, uninstaller |
| Portable | `OEA-Desktop-Portable-x64-0.1.0.exe` | One file, no install; runs from a USB stick |

It is an Electron app, so each build embeds Chromium and Node: roughly 150–250 MB
installed, and the portable executable is a self-extracting archive of the same
payload. It is **unsigned**, so Windows SmartScreen will show "Windows protected
your PC" on first run and needs *More info → Run anyway*; a signed build needs an
Authenticode certificate, which is a purchase and an identity check, not code.
The `.exe` contains no APK and cannot run one.

Smaller alternatives, if size matters more than effort: **Tauri** produces roughly
10 MB by using the system WebView instead of bundling Chromium, and **.NET/WPF**
produces a few MB with no web engine at all. Both would need the platform
adapters in `desktop/src/host/apps.cjs` rewritten against their own APIs; the
launcher behaviour and the tests would carry over. Electron was chosen because it
runs the same renderer as the browser preview, so one UI serves all three targets.

## Install and use

Each target produces its native package:

| Platform | Command | Output |
| --- | --- | --- |
| Windows | `npm run dist:win` | installer + portable `.exe` |
| Linux | `npm run dist:linux` | `.AppImage` (no install) + `.deb` |
| macOS | `npm run dist:mac` | `.dmg` + `.zip`, universal (Apple silicon and Intel) |
| Any host, Windows + Linux | `npm run dist` | both from one machine |

The app opens as a normal resizable window: OEA does not replace the taskbar, the
Dock, the Start menu or the system shell.

### Where the apps come from, per platform

| Platform | Source | Launch |
| --- | --- | --- |
| Windows | Start Menu shortcuts (user and all users), desktop shortcuts, registered Store apps | shell shortcut, or `explorer.exe shell:AppsFolder\<AppID>` for Store apps |
| Linux | every `.desktop` launcher in `$XDG_DATA_HOME`, `$XDG_DATA_DIRS` and `~/Desktop` | the `.desktop` file itself, which is what the desktop's own menu runs |
| macOS | applications visible to System Events (the ones the menu bar and Launchpad show) | `open -a <app>` |

Linux `Exec` lines are **parsed, never shelled out**: quotes group words, the
freedesktop field codes (`%f`, `%u`, `%F`, `%U`, `%i`, `%c`, `%k`, `%%`) are
handled, and the program is started directly. No `$VAR`, no pipes, no globbing, and
nothing the window supplies ever becomes a command line.

Quick tools follow the same rule and are named per platform — Calculator, File
Explorer/Finder/Files, Settings/System Settings, Terminal, Task
Manager/Activity Monitor/System Monitor.

Search, category filters, favorites, recent launches and the accent selection
operate on that native catalog, and pins/recents/accent are stored in the user's
own profile directory. The app list is refreshed on demand.

## Films and subtitles

The Films page is the desktop half of VIP's subtitle work. Choose a folder of
films and OEA reads the subtitles beside them — `.srt`, `.vtt`, `.ass`, `.ssa`,
including a `Subs`, `Subtitles` or `Captions` folder next to the film — pairs each
subtitle with the film whose name it shares (the longest shared name wins, so a
sequel or a trailer does not steal a subtitle), reads the language off the file
name when the name actually says one, and opens the pair in a player that can
draw it.

The subtitle is passed to the player explicitly (`vlc --sub-file=<sub> <film>`,
Media Player Classic on Windows). A player that is not installed is skipped, and if
none of the known players is present the app says so rather than opening the film
with no subtitles — a subtitle the player never loads looks exactly like a
subtitle that does not work. Subtitles whose file name does not name a language
report no language rather than guessing.

OEA does not decode video itself and does not write subtitles on the desktop: VIP
writes them on the phone, and the desktop opens what is already on disk.

## What is shared with Android OEA

The desktop build follows OEA's app-catalog/search/favorites interaction model and
carries over the drawer's accent-insensitive search ranking (label prefix, word
prefix, initials, substring and app-ID matches, with recency as a tie breaker). It
uses the OEA glass/dark visual language, but it does not try to run Android
`Activity`, `PackageManager`, widget-host, Telecom, SIM or notification APIs on a
desktop. Those features require separate desktop implementations and are not
silently faked as working.

SIM, Telecom, call handling, Android widgets, the Android Home role, Camera,
EMAGE and the Android games are **not** desktop features and are not presented as
such. This desktop target is the launcher, host-app integration and film
subtitles, not a port of every Android mini-app.

## Build and verify

```bash
cd desktop
npm ci
npm test          # 32 tests: host adapters, search, preferences, subtitles, the live page
npm run dist:win  # or dist:linux / dist:mac
```

Packages land in `dist/desktop-installer`. The `OEA Desktop` GitHub Actions
workflow runs the tests on Linux and then packages Windows, Linux and macOS in
three parallel jobs, uploading `oea-desktop-windows`, `oea-desktop-linux` and
`oea-desktop-macos`. macOS builds are not notarised, so Gatekeeper needs
*Right-click → Open* the first time.

For the separate Android APK/emulator scripts, see
[OEA on an Android laptop](oea-on-a-laptop.md).
