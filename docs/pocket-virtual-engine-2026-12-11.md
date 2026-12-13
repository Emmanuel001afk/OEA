# Pocket Virtual Engine — design

Date: 2026-12-11, updated 2026-12-13 · Status: **mandatory Pocket routing integrated; API 33+ disposable process/surface bridge added, device verification pending**. See `pocket-process-surface-isolation-2026-12-13.md` for the current fault/rendering boundary. Slices 1–5 landed in #270–#274; subsequent lifecycle, isolation, result-routing and API 26–36 bridge work superseded the opt-in switch and native projection fallback. See `pocket-virtual-matrix-2026-12-12.md` for the current release gate.
Decision owner: the user (two-section model: Clones stay real, Pocket goes virtual).

## Why this exists

1. **The display gate.** On the user's device (Infinix/XOS) Android refuses
   `ActivityOptions.setLaunchDisplayId` with `SecurityException` even when OEA
   launches its own `allowEmbedded` starter, and every task-move API is refused
   (`docs/hns-float-split-deep-dive-2026-12-11.md`, `OeaProjectionLaunch` class
   doc). Real clones are ordinary apps in their own process, so their activities
   can only be shown *somewhere* — and every legal somewhere is blocked on that
   phone. OEA's own apps are unaffected because OEA mounts their Views
   in-process (`OeaHnsRuntime` → `Hosted.OEA_VIEW`).
2. **The signature wall.** A real clone is genuinely re-signed; an app that
   verifies its own certificate (WhatsApp) dies — not fixable at AXML/re-sign
   level (known issue 4). Nothing installed means nothing re-signed, and a
   proxied `PackageManager` can return the *original* signature.

Pocket's job: give third-party apps an embedded, no-VirtualDisplay, no-install
path for **Float, Split and Pocket full-screen**. On API 33+ their View hierarchy
renders in a disposable per-Pocket UI process and crosses to OEA as a
`SurfacePackage`; API 26–32 retain the local compatibility renderer.

## The model (user's rules)

- **Clones tab stays real clones**: installed, own package/UID/sandbox, drawer,
  second accounts, widgets as far as Android allows. Untouched by this design.
- **Pocket = virtual apps**, H&S-only (never Home/search/drawer), one entry per
  platform. The account lives in the pocket instance; floating from the
  original record or from *any* of its clones opens **the** pocket instance.
- Sign-in and full-screen management happen by entering the pocket inside H&S;
  the front door is float/split.
- **Sign-in and sign-up must work** inside a pocket instance (standing
  requirement): the app's full UI stack, TLS through OEA's `INTERNET`
  permission, and the instance's own data directory for session tokens all
  run in the Pocket runtime. API 33+ assigns each per-Pocket process its own
  WebView data-directory suffix; API 26–32 still share Home's WebView directory.
- **Containment**: a pocket crash or guest UI hang must be logged and closed
  without taking down Home (process + surface boundary on API 33+; JVM-only
  compatibility containment on API 26–32).
- **Self-`ApplicationInfo` limit**: `Context.applicationInfo` and
  `Context.dataDir` use Pocket paths, while a direct self
  `packageManager.getApplicationInfo(...).dataDir` retains the installed
  source path. A per-manager `mPM` proxy cannot fix this on API 31+ because
  Android's static cache recomputes via global `ActivityThread.getPackageManager()`;
  global hooks and a 179-method PackageManager facade were rejected as unsafe/brittle.

## Architecture

Package: `com.oea.launcher.pocket` (new), plugged into existing H&S plumbing.

```
PocketIdentity / Environment / Context
                 Verified source APK identity and original signing certs via
                 source-PackageManager delegation; isolated CE/DE files, DBs
                 and preferences; Pocket-wrapped derived contexts.
PocketRuntime    PathClassLoader over the source APK (+ split APKs), Asset
                 Manager with the source APK added, resources wrapper that
                 resolves the app's layouts/drawables against its own package.
PocketActivityStack + LifecyclePolicy / ClientBridge / FrameworkAccess
                 Construct and attach Activity objects without an ActivityThread
                 takeover. Policy-based lifecycle arguments, AndroidX/Fragment
                 and host/config dispatch, per-stack synthetic task IDs, and
                 token-filtered client-service proxies across API 26–36.
PocketSession + ResultRouter
                 Async mount with crash containment, lifecycle forwarding and
                 external Activity results returned through the real host.
PocketIsolatedMount + PocketGuestService0..5 (API 33+)
                 Per-record disposable UI processes; SurfaceControlViewHost /
                 SurfacePackage bridge, one-way commands, first-frame/heartbeat
                 deadlines, fresh-process Retry and Home-owned recovery UI.
```

Integration points (existing code, unchanged shape):

- `OeaHnsStore.CloneRecord.engine` is `INSTALL` for real installed clones or
  `VIRTUAL` for Pocket records. Existing real clones remain real; phone
  Float/Split always resolves to one canonical `VIRTUAL` record per platform.
  Legacy virtual/own-app records normalize on load; there is no opt-out flag.
- `OeaHnsRuntime.howToShow`: `engine == VIRTUAL` → new `Hosted.VIRTUAL`,
  mounted by `PocketSession` (still never `REAL_APP`, never
  `NOT_INSTALLED` — there is nothing to install).
- `OeaFloatingWindows` and `OeaSplitLauncher` resolve originals, real clones,
  secret clones and `ownApp` to the canonical Pocket target. OEA mini-apps stay
  on their in-process view controllers. Installed packages never fall back to
  VirtualDisplay or native adjacent-task launch.
- One instance per platform record; closing the window destroys the session
  (data persists on disk, so the account survives).

## Containment (the metal plate)

1. Every pocket entry point (`mount`, lifecycle callbacks, view handlers)
   runs behind `runCatching` + `PocketCrashBarrier`.
2. A dedicated `Thread.UncaughtExceptionHandler` for pocket-spawned threads:
   log **what crashed** (record id, stage, stack) to logcat + the existing
   fault shield, then close only that window.
3. A watchdog marks the session FAILED (same badge pattern as projection
   windows) instead of leaving a dead view.
4. **API 33+ process boundary**: guest JVM/native failures and guest Looper
   hangs end only that Pocket PID; Home owns first-frame/heartbeat deadlines
   and Retry/Close controls. **API 26–32 honest limit**: native code still
   shares Home's process in the compatibility renderer and is not containable
   by `runCatching`.

## What breaks (accepted up front)

Push/FCM notifications, app widgets, JobScheduler/alarms, `android:process`
multi-process apps, games with anti-cheat (ban risk — not offered), Play
Integrity (fails either way), isolation (all pocket instances and OEA share
one UID — banking apps stay out), hidden-API breakage on Android upgrades.

## Slices (each its own PR, green before merge)

| # | Slice | Acceptance |
|---|-------|------------|
| 1 | ~~`PocketIdentity`~~ **shipped**: package/signature/path proxy, per-instance data dirs (`pocket/PocketIdentity.kt`, `OeaApkSignature.Result.certs`) | ✅ unit tests: original certs returned for a signed fixture, paths are OEA-owned, no write outside instance dir |
| 2 | ~~`PocketRuntime`~~ **shipped**: class loader + resources wrapper (`pocket/PocketRuntime.kt`) | ✅ loads a known class from a fixture APK; resources resolve `R.layout` of the source package; unit tests over the pure parts — delegation rules (platform/host parent-first, app libraries app-first), dex/asset path lists |
| 3 | ~~Record `engine` field + `Hosted.VIRTUAL` wiring~~ **shipped, later made mandatory**: `CloneRecord.engine` (`INSTALL`/`VIRTUAL`, JSON round-trip), `Hosted.VIRTUAL` + `howToShow` branch, install-path guards (`CloneInstall.request` backstop, split/float early-returns, H&S copy). The draft `VIRTUAL_ENGINE_DEFAULT=false` switch was removed; `Engine.INSTALL` remains only for real clones | ✅ all existing tests green; VIRTUAL records never hit install paths (assert in tests: `OeaHnsVirtualEngineTest`) |
| 4 | ~~`PocketSession` + float/split mounting + containment barrier~~ **shipped**: state machine + `PocketContext` proxy + `Activity.attach`-lite bridge mounted through the same `mount()` path all doors use; `PocketCrashBarrier` (stage-tagged `CrashReport`, swallow-at-every-boundary, non-delegating thread handler, watchdog) (`pocket/PocketSession.kt`, `pocket/PocketCrashBarrier.kt`) | ✅ unit tests: report identity (record/stage/component), sink-that-throws cannot crash, state transitions, watchdog verdict; on-device gate (fixture floats, ball-reopens, splits, forced throw closes one window, launcher survives) runs in slice 6's matrix |
| 5 | ~~Pocket UI: create-virtual flow, one-per-platform rule, float-from-any-record targeting~~ **shipped**: Pocket tab "+ Add Pocket App" (device apps only, pocketed platforms excluded), `createVirtual` (idempotent — one per platform), `pocketFloatTarget` swap at every float door (`openFloating`, `launchClone`, H&S row gate), native-crash limit in H&S copy (the draft Pocket switch was later removed) (`OeaHnsStore.kt`, `OeaHnsApp.kt`, `OeaHnsFloatManager.kt`) | ✅ user rules from the model section hold end to end (`PocketUiRulesTest`: one-per-platform, float-from-original-and-clone → the pocket, never Home/search/drawer) |
| 6 | Mandatory Float/Split routing, CE/DE storage isolation, lifecycle/config/result propagation, and API 26–36 token-filtered framework bridge | ✅ integrated and covered by pure-JVM/static checks; genuine Gradle/ART/device checks pending |
| 7 | On-device matrix (WhatsApp sign-in, float, split, rotation/Swap, restart persistence) — `docs/pocket-virtual-matrix-2026-12-12.md` | ☐ pending full build, API 26–36 runtime matrix and physical Infinix XOS sign-off |

## Test plan

- CI: existing 1029+ tests stay green; new unit tests per slice; the workflow's
  structure assertions extended to guard `engine == VIRTUAL` never reaching
  `OeaHnsCloneInstall.request`.
- On-device (required before slice 6): matrix above + crash drill (forced
  exception) + process-death persistence.

## Non-goals

Replacing the Clones section; offering banking apps or games in Pocket;
notifications/widgets/jobs; multi-instance-per-platform (one pocket per
platform is the rule).
