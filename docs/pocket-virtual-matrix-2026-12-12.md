# Pocket on-device verification matrix

Date: 2026-12-12, updated 2026-12-13 · Status: **pending Android 13+ / Infinix XOS device verification of the new process/surface bridge**. See `pocket-process-surface-isolation-2026-12-13.md` for the incident analysis and isolation acceptance drill.

Pocket routing is mandatory for phone Float and Split. There is no longer a
Pocket enable switch, VirtualDisplay fallback or native adjacent-task path.
This matrix is the release gate for calling Pocket device-verified; static
checks and desktop JVM tests cannot reproduce ART hidden-API enforcement,
OEM window/background-launch policy or real third-party application behavior.
For the AEM/Play export analysis and the bounded SCVH text-focus lease drill,
see `pocket-play-delivery-and-float-focus.md`.

Prerequisites:

- Install the APK built from the current branch over OEA with the same signing
  identity (upgrade in place; do not clear data).
- Enable Android **OEA Floating Window** Accessibility service. Keep OEA's
  notification permission enabled if the keep-alive foreground service is used.
- Install the source app under test (WhatsApp) normally and sign into a
  different account there than the one intended for Pocket.
- Have two different phone platforms available for Split. A platform has one
  Pocket account per phone, regardless of which clone/original record opens it.

## Routing and compatibility

| # | Step | Expected |
|---|------|----------|
| 1 | Upgrade over data containing old real clones and a draft Pocket entry | Real clones remain real. Legacy virtual/own-app records normalize to Pocket records; Home/search/all-apps do not show virtual Pocket entries. |
| 2 | H&S → **Pocket** → add WhatsApp | Source APK opens with no install prompt or browser stand-in. On API 33+ its own UI renders in a `:pocketN` process and is embedded through SurfacePackage; API 26–32 use the compatibility renderer. |
| 3 | Try adding WhatsApp again | WhatsApp is not offered a second time; racing requests cannot create two Pocket rows for one package. |
| 4 | Check Home, search, all-apps and clone shelf numbering | Virtual Pocket entries are absent and do not consume clone shelf numbers. |
| 5 | Sign up/sign in inside Pocket, force-stop OEA, reopen | TLS and native login UI work; the account and session survive process death. |
| 6 | Float WhatsApp from the Pocket row | The Pocket account opens in the isolated float on API 33+. Touch, IME, title-bar controls and corner resize work; opening/page taps/scrolling/bubble restore never strand focus, and the first outside tap activates the underlying app. No VirtualDisplay or XOS display-launch gate is involved. |
| 7 | Float from the original package, a real clone and a secret clone | Every door opens the same Pocket account for that phone platform. A duplicate real/secret clone is never opened as a second virtual account. |
| 8 | Open an uninstalled/installed real clone normally from H&S | Normal real-clone open/install behavior still works. Float and Split—not ordinary clone launch—are the Pocket-routed surfaces. |
| 9 | Float OEA Notes/Calculator | Mini-app UI still works. Floating OEA itself ensures its GENERAL own-app record; it never installs a re-signed REAL clone of OEA. |
| 10 | Split WhatsApp with another platform | On API 33+ both panes render in distinct `:pocketN` processes. Same-platform Pocket pairs are rejected with an actionable message. |
| 11 | Split the same OEA mini-app in both panes | Two independent mini-app controllers render; no synthetic clone is created. |

## Window, lifecycle and task behavior

| # | Step | Expected |
|---|------|----------|
| 12 | Navigate several screens deep in Float and Split; exercise header, gesture and three-button Back, including rapid presses | AndroidX/Fragment and Pocket stack navigation work. Float root Back minimizes to its live bubble. Split Back follows the last-touched pane; root Back closes only that pane through an acknowledged surviving-host transition. A frozen guest shows recovery in its own pane and never closes the healthy peer. |
| 13 | Minimize to the ball, background OEA, rotate the phone, then restore | The Pocket Activity receives pause/stop/start/restart/resume and configuration changes without returning to its launcher screen or losing the session. |
| 14 | In Split, navigate in both apps, drag the divider, press **Swap**, rotate | Controllers and navigation state are preserved. Both panes receive configuration changes and resize cleanly. |
| 15 | Launch an external picker/share Activity from Pocket and complete/cancel it | Result code/data return through the real host to the originating Pocket Activity. Closing the owner cancels outstanding result requests. |
| 16 | Use CLEAR_TOP, `finish()`, `finishAffinity()`, task finish and `navigateUpTo` | Existing Activities are reused where requested, caller results are delivered in stack order, and task/affinity finishes close the Pocket cleanly. No launch escapes to an unintended OEA/phone task. |
| 17 | Rapidly tap a control that starts another Activity | Reentrant launches are serialized; no duplicate/stack-corrupted Activity appears. |
| 18 | Open three floats, then try a fourth; close one and retry | The real three-Pocket slot limit is enforced. H&S Doctor/status reports the actual Accessibility, overlay, keep-alive and slot gates. |
| 19 | Leave one float active, then close all floats | Keep-alive runs only while an actual embedded float exists and stops after the last float closes. |

## Isolation, integrity and containment

| # | Step | Expected |
|---|------|----------|
| 20 | Inspect app-created files, databases and preferences via a fixture app | Reads/writes stay under that record's Pocket CE/DE roots. SharedPreferences names and SQLite databases/sidecars cannot collide with OEA, the original app or another Pocket. |
| 21 | Request device-protected storage before/after unlock in a fixture | CE and DE remain separate Pocket namespaces; reset/delete clears instance files and both preference stores. |
| 22 | Try `../`, absolute-path, database-sidecar and symlink escape probes in a fixture | Every escape is rejected or confined to the instance root; `:memory:` SQLite remains in-memory. |
| 23 | Run an app that reads its package/signing certificate and `ApplicationInfo` | Source signing certificates are preserved; `context.applicationInfo` and `context.dataDir` report Pocket paths. Known accepted limit: a direct self `packageManager.getApplicationInfo(...).dataDir` still reports the source package path (see decision below). |
| 24 | Run on Android 8/8.1 (26/27), 9 (28), 10/11 (29/30), and 12–16 (31–36) emulators/devices where available | Correct client bridge family installs per SDK; only synthetic Pocket tokens are intercepted. API 26–32 explicitly use the compatibility renderer; API 33–36 create isolated surfaces/processes. API 36 exercises both `Singleton.mInstance` and private `mKnownInstance` caches. |
| 25 | Force an uncaught main fault, worker fault, native abort, startup block and post-start UI block | On API 33+ Home and the other Split pane stay responsive. Open/first-frame/heartbeat deadlines produce Retry/Close; Retry uses a fresh PID. Stability identifies record, stage, guest PID/process and component. |
| 26 | Run an app with WebView login, GMS caller-identity checks, push/FCM, alarm/job, `android:process`, or Play Integrity | Per-process WebView suffix is used on API 33+. Record remaining UID/package/process-name and service limitations honestly; containment must not be claimed as GMS/WhatsApp/Play Integrity compatibility. |
| 27 | Stage-B experiment in OEA Settings (optional diagnostic only) | Clearly labelled experiment runs independently. No normal Float/Split path depends on Stage-B or creates a projection session. |
| 28 | Open one Pocket in Float and full-screen with different bounds; from a fixture's Application, navigate to a self Activity, close the full-screen window, then repeat from the still-open Float | Each Activity keeps its own size/orientation qualifiers. Closing the newest window restores the surviving window's router; no self-intent escapes to ATMS or becomes a cross-UID SecurityException. |
| 29 | Deny/delay Activity start and overlay attachment during Float Expand, full-screen → Float and Split pane hand-off; also deliver a destination after the 5 s deadline | Source UI/session stays open with an actionable message on refusal or timeout. Source closes only after overlay attachment or destination `onCreate()` acknowledgement; a late unowned host finishes instead of duplicating the session. |

## Build and sign-off gates

| Gate | Result |
|------|--------|
| Full Gradle debug/release compile, resource linking, unit tests and R8 APK build | ☐ pending CI environment with Android SDK/Maven artifacts |
| HiddenApiBypass 6.1 (compileSdk 35; 6.2 requires compileSdk 37) resolves from Maven and R8 keep rules are packaged | ☐ pending full build |
| API 26–36 bridge/lifecycle matrix (step 24) | ☐ pending emulators/devices |
| Infinix XOS matrix steps 1–23 and 25–27 | ☐ pending physical phone |
| WhatsApp sign-in, persistence and containment (steps 5, 13, 25) | ☐ pending physical phone |

## Physical-device incident — 2026-12-12 16:41

Two attached single-incident exports were byte-for-byte identical. Both reported
record `vmxkl1jne_190` contained at `ATTACH` on `pocket-prepare` with:

```
Android's Activity client bridge could not be prepared: android.util.Singleton.mInstance
```

AOSP API 31–35 still declares private `Singleton.mInstance` and API 31–35 still
uses `ActivityClientControllerSingleton.mKnownInstance`; this was not an
intentional SDK field removal. Pocket had already installed its scoped
`android.util.Singleton` exemption, but then unnecessarily required
HiddenApiBypass's raw `Class.iFields`/`sFields` walker to find the field first.

The follow-up candidate uses ordinary Java reflection first after the scoped
exemptions (also the upstream maintainer's recommended pattern when raw field
walking fails), retaining the raw walker only as a fallback. If both paths fail,
the original reflection exception and stack are reported, with API-level context
suppressed rather than hidden behind an executor wrapper. Single-incident
Downloads now include the same Android/device header as full diagnostics, and
incident bodies include the exception class.

**Status: fix candidate, not device-proven.** The original exports omitted the
phone model and API level. After installing the identically signed follow-up APK,
repeat steps 2, 6, 7, 10 and 12–16 on the physical phone and export any new
incident. Do not mark the matrix device-verified until source UI renders, input
and navigation work, and separate account persistence is demonstrated.

## Self-`ApplicationInfo` decision

A narrow `ApplicationPackageManager.mPM` proxy was investigated and rejected
using the API 31 and 34 AOSP sources. `getApplicationInfoAsUser` calls the
static `PackageManager.getApplicationInfoAsUserCached`; that cache recomputes
through `ActivityThread.getPackageManager()`, not the manager instance's
`mPM`. Such a proxy is ineffective, while replacing the process-global service
or cache would make Pocket identity leak across callers. Implementing a full
`PackageManager` subclass requires 179 abstract delegates on API 36. The safe
boundary is therefore unchanged: preserve the real source PackageManager and
certificates, isolate `Context.applicationInfo`/`Context.dataDir`, and treat
direct PM-reported source data directories as a documented compatibility
limit pending device evidence that a target app depends on them.

## Local checks already completed (not device sign-off)

- Kotlin static checker: **479 sources passed** after the incident follow-up.
- Original standalone pure-JVM suites: **35/35 passed**, covering Pocket
  routing/UI/split policy, real-clone reconciliation, storage confinement,
  lifecycle arguments, SDK bridge selection, finish/navigation policy,
  result-registry lifecycle and virtual-engine rules. The added reflection-order
  and incident-export regression tests run in Gradle CI.
- Targeted API 36 Kotlin type-check passes for the real Pocket/H&S runtime,
  Float/Split/full-screen hosts, Float manager and Accessibility overlay
  service (deprecation warnings only).
- Stage-B diagnostics package compiles against the API 36 platform jar with
  `tools/projection-compilecheck` (non-fatal warnings only).
- The four edited shell-only verification steps in `oea-apk.yml` pass locally.
- All **3 workflow files** pass `tools/check-workflows.py` with PyYAML installed.
