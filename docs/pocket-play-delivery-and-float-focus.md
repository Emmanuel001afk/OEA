# Play-delivered apps, AEM Store startup, and floating-window focus

Status: **code/test candidate; physical Infinix X6525 acceptance still required**.
This note separates the supplied API 33 stability export, the AEM Store source
and read-only Supabase health checks, and the AOSP API 33 window/input rules.
JVM tests and emulator CI are not physical-device acceptance.

## Scope and working control

AEM Store and platforms installed through it do work in Pocket Float/Split;
Pocket virtualization is not generally broken. In the supplied export,
`pmxmyr7di_518` / `com.aem.store` reached isolated guest pre-draw at
`07:28:42.328` with `preDraw=true`, `attached=true`, and a `633x803` surface.
Record #11 is a user/system force-stop after first frame, not an AEM crash.

AEM is therefore a working control, not the primary compatibility target. The
compatibility question is why particular Google Play-delivered builds fail.
"Installed from Play" is not itself one crash mechanism.

## What the export proves about Play-delivered apps

OEA already loads `ApplicationInfo.sourceDir` plus every `splitSourceDirs` entry.
A split APK alone is consequently not a diagnosis. The recorded failures have
distinct causes and must not be collapsed into "Play apps are complex":

| Evidence | Classification and safe boundary |
|---|---|
| #14 GTWorld: PairIP reports an `UnsatisfiedLinkError` while loading `libpairipcore.so` from `split_config.arm64_v8a.apk` | Play application-protection/native-loader incompatibility. Do not disable or impersonate PairIP. Path compaction now preserves the library and trailing linker error in short fault rows. |
| #15 and #21: `SIGSEGV/SEGV_MAPERR`, address `0x6a8`, during `FlutterJNI.performNativeAttach` / `FlutterEngine.attachToJni` in `libflutter.so` | Native guest crash during `CREATE_VIEW`. The export does not assign these records a source package; do not invent one or claim a Dart-level fix without package and tombstone context. |
| #18 eBay: launcher `MainActivity` `ClassNotFoundException` on adopted storage | Consistent with a stale launcher or unavailable dex component, but the truncated record cannot distinguish them. Runtime now resolves the installed launcher on Pocket's worker and retries once only if a newly resolved component differs. Home refreshes saved history asynchronously. |
| #19 Cowrywise and #20 Carlcare, and the 2026-12-19 TikTok export: GMS Dynamite `Unknown calling package name` | Android sees OEA's Linux UID calling for another package. A guest package name does not change its UID/signature identity, and spoofing GMS caller identity is not a safe compatibility fix. The guest now presents Play services as unavailable instead (`PocketGmsGate`): GMS service binds are refused and GMS's code-loading context is absent, so SDKs follow their shipped no-GMS paths — measurement disables itself, GoogleApi reports an ordinary connection failure — and the identity-checked IPC that killed the window before first frame is never placed. The phone's real GMS stays untouched for OEA itself. It is a class, not one app. |
| #10 and #16: notification manager rejects UID `10464` acting for another package | Cross-UID platform security boundary. Keep notification containment; do not relax Android's caller check. |
| #23 WhatsApp: missing native `BreakpadManager.setUpBreakpad` | Build/ABI/native-library provisioning mismatch in that guest; distinct from sign-in or Play Integrity. |
| #6, #7, #8, #13, #17: `PocketStoragePolicy` rejects absolute `getDatabasePath` inputs | Containment is working as designed. Inspect each call stack before mapping a legitimate framework path; do not allow arbitrary absolute paths. |
| #24–#51: Transsion DeskClock NPE inside its own `onCreate` across four slots | Vendor app-internal startup fault, also proving that not every failure came from Play delivery. Guest-reported faults already increment compatibility history; repeated records represent repeated open/retry attempts. |

Direct GitHub APKs can avoid Play-specific delivery/protection on some builds,
but distribution source alone guarantees nothing: a sideloaded build can still
use GMS caller checks, Play Integrity, split/native code, or protected storage.
Likewise, Play Integrity verdicts and paid/licensed app checks cannot honestly
be fixed by hiding OEA's identity.

## Why a floated app could trap phone input

PR #284 deliberately stopped opening `TYPE_APPLICATION_OVERLAY` windows as
focusable because doing so froze phone-wide input. Reverting that change is not
a fix. At the same time, three later/remaining paths undermined the intended
non-focusable boundary:

1. `PocketIsolatedMount.showFirstFrame()` called `surfaceView.requestFocus()` on
   every resumed isolated mount. On API 33, AOSP `SurfaceView.onFocusChanged()`
   calls `IWindowSession.grantEmbeddedWindowFocus()` for the SCVH input token.
   Thus a float could request embedded focus at first frame even while its
   overlay window carried `FLAG_NOT_FOCUSABLE`.
2. Restoring a bubble unconditionally made the overlay focusable although no
   text editor had been tapped.
3. Any overlay `ACTION_DOWN`, including title/footer interactions, borrowed
   focus; cleanup relied heavily on `ACTION_OUTSIDE`. General WebView taps are
   not proof that an HTML editor is active.

`FLAG_NOT_TOUCH_MODAL` remains set in both states. Under API 33 WindowManager
rules, outside pointers should pass to the underlying app; the flags alone do
not prove why XOS appeared to ignore outside touches. The unconditioned SCVH
focus grant and focusable restore are verified code paths, while the exact XOS
input-dispatcher sequence still requires on-device confirmation.

## Implemented bounded text-input lease

- Open, first frame, bubble restore, title drag, controls, resize, and rotation
  do not request Float text focus.
- SCVH guest content has its own input channel, so a small guest root observes
  DOWN, the first slop-crossing MOVE, tap UP (after click handling), and CANCEL.
  Only floats enable these one-way notifications; no MOVE stream crosses Binder.
- A content DOWN provisionally clears only `FLAG_NOT_FOCUSABLE`, retaining
  `FLAG_NOT_TOUCH_MODAL`. When the overlay actually gains window focus, Home
  focuses its `SurfaceView`, explicitly triggering Android's embedded-window
  focus grant and re-granting after SurfacePackage rebind.
- After tap UP, Home asynchronously asks the guest whether a real editor is
  active. Active IMM connections cover WebView and Compose; a focused native
  `EditText` has a bounded OEM-timing fallback. A focused WebView alone is not
  treated as an active HTML editor.
- The initial probe has an absolute 900 ms bound and short retries. While an
  editor holds focus, a 1.2 s revalidation detects JS blur, dismissed input, or
  a guest that stops answering. A missing input reply never kills the guest;
  it simply returns focus to the phone. Back retains its separate watchdog.
- A generation token rejects late replies. Scrolling, outside touch, actual
  overlay window-focus loss, companion-task pause/stop when that optional host
  exists, minimize, Back, close, and another float borrowing focus all
  invalidate pending work and release the guest editor.

This is designed to preserve typing and PR #284's phone-freeze protection, but
**typing into a virtual/embedded SCVH editor from a system overlay IME still
needs physical proof**. `showSoftInput()` returning or an AIDL reply alone is
not that proof.

## AEM Store startup and the separate HTTP 402

The shipping AEM Android UI is Capacitor/React: `mobile-index.html` loads local
`/src/main.tsx`, and its hero strings/assets are bundled by Vite. The nested
Supabase catalog request uses ordinary asynchronous `fetch`; it does not block
Android class loading or the local module/hero from being scheduled. The visible
`Catalog refresh failed: ... 402` toast is not a touch-routing signal.

Read-only checks of the connected AEM project found:

- Postgres: `ACTIVE_HEALTHY`; catalog data exists (**7 applications, 63
  releases, 92 artifacts**).
- REST/PostgREST: `UNHEALTHY` (`Service health check failed`).

No project, schema, key, or billing setting was changed, and the exact gateway
reason for HTTP 402 is not guessed from the status code alone.

PR #292 supplied two concrete Float changes retained by this branch: Pocket's
default footprint is now **78% × 56%** (leaving a useful outside-touch area), and
API 33+ isolated Pocket no longer launches `OeaHnsFloatHostActivity` merely to
draw. Avoiding that unnecessary transparent Activity/task transition can reduce
cold-open work and avoids disturbing the underlying task; the Activity is now
created lazily only if the guest needs `startActivityForResult`. This is a
startup-path improvement, not yet a measured millisecond claim on the phone.

The old export has only a guest pre-draw timestamp, not mount-start or WebView
content-paint timing; its `visibleLeaves=0` also means pre-draw must not be
called first contentful paint. Mount diagnostics retain PR #292's monotonic
`guestBindToFirstPreDrawMs` across rebinds and add cached `bindMs`,
`guestToSurfaceMs`, `surfaceToPreDrawMs`, and mount `startupMs` segments.
Launcher reconciliation was kept off the main/first-frame path for this reason.

AEM-side timing should separately record `MainActivity.onCreate`,
`WebViewClient.onPageCommitVisible`, first React hero commit, and catalog query
completion. Only if catalog latency is shown to delay useful UI should AEM add
a stale cached catalog with non-blocking reconciliation. The local hero should
never await Supabase. No speculative catalog/cache rewrite is included here.

## Separate confirmed Home crash

Records #1–#5 are Home main-thread crashes, not guest crashes:
`OeaVipPlayerActivity.openEntry()` zeroes video dimensions while a previously
posted `fitVideo()` runnable can still execute. The old lambda divided by those
zeroes and rounded NaN. Sizing is now recomputed and validated inside the posted
runnable; zero/negative, collapsed, non-finite, and overflowing geometry returns
without changing layout. This addresses OEA process restarts but is not claimed
as the direct cause of AEM's outside-touch failure.

## Physical X6525 acceptance drill

1. Upgrade in place without clearing Pocket data. Float AEM Store over a third
   app whose buttons and scrollable content are visible outside the float.
2. At first visible UI, **without touching the float**, use the underlying app,
   system Back/Home, and Recents. Every first outside tap/scroll must work.
3. Tap an AEM link/card and scroll it, then immediately use the underlying app.
   No 2–5 Home presses may be needed; no keyboard may appear for a page tap.
4. Tap a real HTML search field. Verify characters actually enter the guest,
   then tap an underlying-app control once. The keyboard must hide/yield and
   that control—not just a focus-release tap—must activate.
5. Repeat with a native Android `EditText` Pocket app. Drag the title, resize,
   minimize/restore, rotate, open a picker, and background/foreground the task;
   the phone must retain immediate input each time.
6. Open three floats and move between editors and outside apps. At most one
   float borrows input focus, and closing all restores ordinary phone behavior.
7. Open the updated Play-delivered app after a launcher change and inspect
   Stability. PairIP/GMS/Integrity failures must remain honest compatibility
   limits, never be reported as fixed by launcher reconciliation.
8. Export Stability and compare cold/warm AEM `startupMs` segments with AEM's
   own `onPageCommitVisible` and catalog timings before claiming an optimization.
