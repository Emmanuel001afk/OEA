# Pocket process + surface isolation

Date: 2026-12-12 UTC (device export 2026-12-13, UTC+1)  
Status: **implementation candidate; JVM/CI and physical-device acceptance required**

## Incident and shared root cause

`oea-stability-2026-12-13-0252.txt` records two different apps failing on
`main_home`:

- Gallery / GMS: uncaught `SecurityException: Unknown calling package name
  'com.gallery20'`.
- WhatsApp: a contained native Breakpad `UnsatisfiedLinkError`, followed by an
  uncaught cross-UID `SecurityException` while starting
  `com.whatsapp/.corruptinstallation.CorruptInstallationActivity`.

Both exceptions escaped onto Home's main Looper. `OeaFaultShield.escalate()`
then deliberately delegated/killed the PID because an unwound main Looper
cannot safely be pumped again. That explains the inactive old UI and loss of
the launcher session. It does **not** establish that Android revoked
`ROLE_HOME`.

There was also a general routing defect beneath the process problem:
`Instrumentation.execStartActivity(..., target: Activity?, ...)` only offered
self-package Intents to Pocket when `target != null`. Application/Context
callers could bypass Pocket and reach ActivityTaskManager as OEA. In addition,
routing was not installed until after `Application.onCreate()`.

## One boundary for Float, Split and full-screen

On Android 13+ (API 33+), all three hosts use `OeaHnsRuntime` →
`PocketIsolatedMount` → one of six non-exported `PocketGuestServiceN` process
slots (`:pocket0` … `:pocket5`). A process slot is leased to only one Pocket
record. Two live hosts for the *same* record may share it briefly during a
Float/full-screen hand-off; two different records never share it.

```text
HOME PROCESS                              DISPOSABLE POCKET PROCESS
OeaHnsHost / Split / Float                PocketGuestServiceN
  PocketIsolatedMount                       WindowContext + sized Configuration
    SurfaceView (Z-on-top)                  SurfaceControlViewHost
      SurfacePackage  <---- Binder ---->      PocketSession / ActivityStack
    title bar / Cancel / Retry / Close        guest Application + providers
    40 s open / 8 s first-frame deadline      guest Activities + ViewRootImpl
    20 s resumed-UI heartbeat                 guest threads + native libraries
    1 s non-blocking Back deadline            one-way commands / sync replies
```

Only the Parcelable `SurfaceControlViewHost.SurfacePackage` and bounded IPC
messages cross the boundary. View objects never cross processes and no View
hierarchy is inspected off-main.

### Surface, input and resize contracts

- Home starts `open` only after its `SurfaceView` is attached, has non-zero
  bounds and exposes `SurfaceView.hostToken`.
- `setZOrderOnTop(true)` is required by AOSP's `setChildSurfacePackage` input
  contract. Float's resize grip therefore lives in a separate Home-owned
  footer, never on top of the guest surface.
- The guest creates an independent outbound `SurfacePackage` copy, sends it to
  Home and releases that copy in `finally`. Home either passes its received
  package to `SurfaceView` (which takes ownership) or releases it if the
  generation is stale. The guest separately retains/releases its control
  package and `SurfaceControlViewHost`.
- A retained `WindowContext` supplies display-area configuration where the OEM
  permits it; its `release()` runs with the surface teardown. A display/
  configuration context plus explicit forwarding is the OEM fallback.
- Resizes call remote `relayout` at most once per 32 ms tick with trailing
  dimensions. Width/height/orientation qualifier changes update the guest
  `Configuration`; pixel-only changes need only relayout.
- Split Swap/orientation reuses each controller, which detaches its `SurfaceView`
  and makes Android release the old child package. The mount retains the guest
  PID/ActivityStack/SCVH, requests an independent package through one-way
  `rebindSurface`, verifies the unchanged host input token, and waits for a new
  guest pre-draw before revealing it. A wedged rebind has the same 8-second
  deadline; a changed window token fails closed.
- Home keeps loading UI (with **Cancel**) until the guest reports an actual
  pre-draw frame. Surface construction alone is never presented as proof that
  pixels rendered.

### Non-blocking control and external navigation

Every `IPocketGuestService` method is `oneway`. Home can never block inside a
guest Looper on Back, resize, lifecycle, heartbeat or Close.

- Back carries a request ID and has both a host-action deadline and a mount-
  owned 1-second expiry. The mount watchdog is queued first and distinguishes
  `HANDLED`, `UNHANDLED` and `RECOVERED`. Expiry removes the ID, stops the
  unresponsive guest, publishes recovery UI, and completes every pending rapid
  Back as `RECOVERED`; late replies are ignored. Recovery never masquerades as
  root navigation, so it cannot close a Split peer before Retry/diagnostics.
- Unhandled root Back follows an explicit host policy: full-screen finishes;
  Float minimizes to its live bubble (header, predictive gesture and key Back
  share one path); Split targets the last-touched pane and transitions the
  surviving pane through an acknowledged full-screen host.
- Float ↔ full-screen/Split hand-offs are fail-closed for the source session.
  Pop-to-Float waits for actual overlay attachment (with a 5-second transparent
  host deadline). Float Expand and Split pane-close wait for the destination
  Activity's `onCreate()` acknowledgement (5-second deadline): silent Android
  background-launch denial or timeout retains the source, and a late duplicate
  host finishes itself.
- A resumed guest receives a heartbeat every 4 seconds. One outstanding probe
  that goes unanswered for 20 seconds produces Home-owned recovery UI. Paused
  or minimised guests are not heartbeat-killed.
- A guest fatal `onFailed` report is decoded and retained on its Home Attempt
  on the Binder thread **before** posting to main. Android kills the guest as
  soon as that call returns; retaining it first prevents the death callback
  from winning the main-Looper race and mislabelling a JVM crash as an
  unreported process exit.
- A genuinely unreported disconnect releases/unbinds the dead Attempt
  immediately, blocks automatic relaunch, and keeps Cancel responsive while a
  daemon worker queries OEA's own `ApplicationExitInfo` at roughly 100/350/850
  ms (1.3 s Home deadline). Exact PID + `:pocketN` process name + death-time
  window plus the Attempt's start timestamp prevent a recycled PID from being
  blamed. The report front-loads Android's reason/status/subreason (for example `CRASH_NATIVE`/`SIGSEGV`, `SIGNALED`/
  `SIGKILL`, `LOW_MEMORY`, `EXIT_SELF` or `FREEZER`) and startup/frame phase;
  PSS/RSS, system description and bounded ANR text go into Recent Pocket
  mounts. The hidden `getSubReason()` API is never called: its subtype is read
  only best-effort from Android's public diagnostic `toString()` and omitted if
  an OEM uses another format. If the OEM publishes no record, the report says so rather than
  guessing. For `CRASH_NATIVE`, the same off-main worker streams Android's API 33 protobuf
  tombstone with an 8 MiB ceiling, exact-PID rejection and ten-frame cap. It retains the signal
  and `SEGV_*` code, fault address, crashing TID/name, abort/GWP-ASan/Scudo causes and native
  `.so!symbol` frames; registers, memory dumps, FD tables and mappings are skipped, never exported.
  A missing or malformed tombstone says that the native thread/library is unknown. Home-synthesized
  process reports never borrow `PocketIsolatedMount`'s stack or claim the guest crashed `on main`.
- Guest delayed self-retirement uses a generation token. The final token check
  and kill signal hold one monitor, so an already-running 1.2 s timer cannot
  kill a service that a new `onBind`/`open` has just reactivated. `onUnbind`
  closes its current session snapshot synchronously on the service main thread
  instead of posting a lambda that could close a newly rebound session.
- Fault TSV remains 11 columns. `POCKET_GUEST` records render the actual guest
  thread plus `:pocketN(pid)` in their header and name Home's observer only in
  the containment line. Even a fatal guest VM error maps to Home `CONTAIN`.
- Reset/delete remains fail-closed: it captures the original service Binder and
  PID, force-stops only the record's host(s), then waits off-main for Binder
  death plus a missing/changed `/proc` cmdline before erasing anything. Game
  Boost excludes an entire OEA process before expanding `pkgList`, so Clean RAM
  cannot target `:pocketN` through a secondary package entry.
- Genuine external Intents and Activity results cross back to Home and launch
  through the real OEA host Activity. Home rejects any explicit self-package
  Intent that somehow reaches this boundary and catches parcel/launch/security
  failures back into the guest's navigation result.
- Self-package routing is now unconditional for both Instrumentation overloads
  and is installed before `Application.onCreate()`. Startup self-intents queue
  until the initial Activity is mounted; teardown self-intents are consumed.
  Same-record windows publish an atomic latest-active routing snapshot, and
  closing the newest restores the surviving window instead of leaving a null
  router. Each ActivityStack also owns pane-sized `Resources`, so one surface's
  resize cannot overwrite another surface's configuration qualifiers.

### Death, retry and data reset

- `OeaApplication` recognises `:pocketN` before touching Home's data store,
  watchdog, runtime, engines or receivers. Guest processes share OEA's UID and
  private Pocket files, so they deliberately are **not**
  `android:isolatedProcess="true"` services.
- Each process sets a deterministic per-record WebView data-directory suffix
  before guest startup.
- The guest service reports its PID synchronously before WebView storage/native setup or guest
  code. Non-blocking one-way milestones then advance monotonically (lock-free against out-of-order
  Binder dispatch) through WebView, sized WindowContext, SCVH creation, ATTACH/RESOLVE/LOAD,
  APPLICATION, CREATE_VIEW, MOUNT, SCVH view attachment and SurfacePackage transfer; an unreported
  death names the last exact pre-surface phase.
  Home signals a PID only when its same-UID Binder is alive and, when readable,
  `/proc/<pid>/cmdline` matches the expected `:pocketN` name.
- Uncaught guest faults synchronously flush a bounded report to Home's Binder
  thread and then kill only the guest PID. Native death/OOM without a JVM
  report arrives through Binder death and is labelled honestly as process
  death, not guessed to be a specific native exception.
- Retry kills the failed attempt and quarantines its slot for 1.5 seconds,
  selecting a fresh slot/process rather than reusing an old ClassLoader,
  `Application` or native library. Normal Close gets a 650 ms lifecycle grace
  before retirement. If Home itself dies, dropped bindings retire orphans.
- Pocket reset/delete closes and kills live guests, then checks Binder death
  plus `/proc/<pid>/cmdline` off-main for up to 2.5 seconds before clearing that
  record's CE/DE files and preferences. Reopening is blocked meanwhile. If
  reaping cannot be confirmed, the operation fails closed and data is kept.

API 26–32 retain `PocketSession`'s local compatibility renderer with the
contained navigation fixes. The AOSP API-floor audit found that API 30 lacks
`SurfacePackage(SurfacePackage)` and API 30–32 lack
`SurfacePackage.notifyConfigurationChanged()` (both are present in the Android
13/API 33 sources); using them anyway would cause `NoSuchMethodError` despite a
compileSdk 36 build. The UI and docs therefore do not claim process or
native-crash isolation below API 33.

## What this does not fix by itself

Process isolation protects OEA; it does not change Linux UID/package ownership.
GMS can still reject `com.gallery20` because the caller belongs to OEA's UID,
and WhatsApp can still enforce native/Breakpad or installation-integrity
checks. Play Integrity, FCM/push, jobs/alarms, secondary `android:process`
components and system-registered Activity subwindows/dialog tokens remain
compatibility limits. No fake package identity or stand-in UI is used. When a
guest cannot run, OEA shows the real stage/reason and offers **Try again**,
**Open installed app**, **View diagnostic in Stability**, and **Close**.

Restoring the default-Home role is a separate user action if another launcher
actually answers the Home button: **Android Settings → Apps → Default apps →
Home app → OEA** (XOS may place this under **App management → Default app**),
or **OEA → System Tools → Default Home app**.

## Verification split

CI can prove compilation/AIDL/R8, process-slot and deadline policy, routing
order, manifest isolation, bounded report handling and single-winner state
machines (`PocketGuestPolicyTest`, `OeaApplicationProcessTest`,
`tools/check-pocket-isolation.py`). CI cannot prove OEM SurfaceFlinger/input
behavior or third-party app compatibility.

Physical API 33 Infinix acceptance must cover:

1. Gallery and WhatsApp in Float, full-screen and Split: either genuine pixels
   and working touch/IME/Back, or a detailed recovery panel while Home remains
   responsive—never an inactive launcher or automatic black close.
2. Startup block, post-start UI block, uncaught main fault and native abort
   fixtures: Cancel/Back deadline, heartbeat recovery, Retry in a new PID, and
   survival of the other Split pane.
3. Divider drag, Swap, rotation, minimise/restore, Float↔full-screen hand-off,
   external picker result/cancel, and reset/delete with a live guest.
4. Confirm `adb shell pidof` / process names show distinct `:pocketN` PIDs and
   a fresh PID after Retry; export Stability diagnostics with the guest stack.
5. For any `process` fallback, verify that the exported report names Android's
   exit reason/status and phase. Cross-check with
   `adb shell dumpsys activity exit-info com.oea.launcher`. `CRASH_NATIVE`
   proves guest native failure + successful Home containment, not guest app
   compatibility; `EXIT_SELF` or an unexplained `SIGKILL` while the host is
   foreground must be investigated as OEA/OEM lifecycle behavior.
6. Separately record whether Gallery/GMS and WhatsApp themselves remain
   incompatible; containment success must not be reported as app compatibility.
