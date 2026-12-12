# Pocket Virtual Engine — design

Date: 2026-12-11 · Status: design accepted; **slices 1–5 shipped** (#270–#274); slice 6 checklist written, pending device sign-off — see the table below.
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

Pocket's job: give third-party apps the rendering path OEA's own apps already
have — in-process, no display, no install — for **floating and split screen
only**.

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
  run in-process. Documented v1 limit: WebView-based logins share the
  process's single WebView data directory; native login UI is unaffected.
- **Containment**: a pocket crash must be a contained bomb — logged, closed,
  never taken down with the launcher (JVM-level; see Limits).

## Architecture

Package: `com.oea.launcher.pocket` (new), plugged into existing H&S plumbing.

```
PocketIdentity   proxy PackageManager/Context — package name, paths and
                 ORIGINAL signing certs of the source APK, so the app's own
                 integrity checks pass. Own data dir per instance:
                 filesDir/pocket/<recordId>/data.
PocketRuntime    PathClassLoader over the source APK (+ split APKs), Asset
                 Manager with the source APK added, resources wrapper that
                 resolves the app's layouts/drawables against its own package.
PocketSession    creates the app's Activity objects inside OEA's process with
                 a hooked Instrumentation-lite (constructor + attach +
                 lifecycle calls we make ourselves — no ActivityThread
                 takeover in v1), then mounts the resulting View through the
                 SAME path OEA_VIEW uses: float window, ball, split pane.
```

Integration points (existing code, unchanged shape):

- `OeaHnsStore.CloneRecord` gains `engine: REAL | VIRTUAL` (JSON default REAL,
  so every current record is unaffected). Pocket records are created VIRTUAL
  when the engine is available.
- `OeaHnsRuntime.howToShow`: `engine == VIRTUAL` → new `Hosted.VIRTUAL`,
  mounted by `PocketSession` (still never `LIVE_WINDOW`, never
  `NOT_INSTALLED` — there is nothing to install).
- Float/split launchers already route own-app records in-process
  (`openFloating`'s else-branch, `splitTarget`'s own branch); VIRTUAL records
  take those same branches — the "Install" mis-routing class of bugs is
  already fixed for in-process records (#266).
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
4. **Honest limit**: JVM exceptions are containable; a crash in native code
   inside the shared process is not — that risk is the price of in-process
   execution and is stated in the UI copy for enabling virtual mode.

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
| 3 | ~~Record `engine` field + `Hosted.VIRTUAL` wiring + flag (off by default)~~ **shipped**: `CloneRecord.engine` (`Engine.INSTALL`/`VIRTUAL`, JSON round-trip), `Hosted.VIRTUAL` + `howToShow` branch, pocket flag (`VIRTUAL_ENGINE_DEFAULT=false`), install-path guards (`CloneInstall.request` backstop, split/float early-returns, H&S copy) (`pocket/OeaHnsStore.kt`, `OeaHnsRuntime.kt`) | ✅ all existing tests green; VIRTUAL records never hit install paths (assert in tests: `OeaHnsVirtualEngineTest`) |
| 4 | ~~`PocketSession` + float/split mounting + containment barrier~~ **shipped**: state machine + `PocketContext` proxy + `Activity.attach`-lite bridge mounted through the same `mount()` path all doors use; `PocketCrashBarrier` (stage-tagged `CrashReport`, swallow-at-every-boundary, non-delegating thread handler, watchdog) (`pocket/PocketSession.kt`, `pocket/PocketCrashBarrier.kt`) | ✅ unit tests: report identity (record/stage/component), sink-that-throws cannot crash, state transitions, watchdog verdict; on-device gate (fixture floats, ball-reopens, splits, forced throw closes one window, launcher survives) runs in slice 6's matrix |
| 5 | ~~Pocket UI: create-virtual flow, one-per-platform rule, float-from-any-record targeting~~ **shipped**: Pocket tab "+ Add Pocket App" (device apps only, pocketed platforms excluded), `createVirtual` (idempotent — one per platform), `pocketFloatTarget` swap at every float door (`openFloating`, `launchClone`, H&S row gate), Pocket switch in H&S Settings with the native-crash limit in its copy (`OeaHnsStore.kt`, `OeaHnsApp.kt`, `OeaHnsFloatManager.kt`) | ✅ user rules from the model section hold end to end (`PocketUiRulesTest`: one-per-platform, float-from-original-and-clone → the pocket, never Home/search/drawer) |
| 6 | On-device matrix (WhatsApp sign-in, float, split, restart persistence) + enable for the user's phone — checklist written: `docs/pocket-virtual-matrix-2026-12-12.md` | matrix signed off (pending device: steps 1–14 + crash drill + persistence, then default-on) |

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
