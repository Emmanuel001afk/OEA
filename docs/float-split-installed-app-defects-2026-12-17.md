# Floating window and Split screen defects on device-installed apps (2026-12-17)

Status: **code/test candidate; physical-device acceptance required.**
Scope: Float and Split as they run *original phone apps* — anything that is
not an OEA mini-app. Both doors are Pocket-routed (a real installed app runs
in its Pocket account inside an OEA window), so this pass reviewed that
pipeline end to end: `OeaFloatingWindows` → `OeaHnsFloatManager` →
`OeaHnsRuntime.mount`, `OeaSplitLauncher` → `OeaHnsSplitActivity`, the saved
app-pair path, the "OEA Floating Window" accessibility host, and the Console
package entry points. The Stage-B projection experiment was not touched.

No device was available in this session. Every defect below is code-verified
(static reading, with the reasoning recorded next to it); the fixes are pinned
by JVM tests where the logic is pure, and the rest by the device checklist at
the end.

## Defects found and fixed

### 1. Disabling "OEA Floating Window" orphaned every open float (Float)

`OeaFloatingWindowService.onUnbind`/`onDestroy` cleared only the service's own
workspace window. Pocket float sessions whose window type is
`TYPE_ACCESSIBILITY_OVERLAY` — hosted on that service's authority — were left
in `OeaHnsFloatManager.sessions`: invisible zombies that still held one of the
three `MAX_WINDOWS` slots, kept the foreground keep-alive service running,
kept their guests mounted, and could not be closed from the window that no
longer existed. The user-visible result is the old "All 3 slots are open.
Close one first." state with nothing on screen to close; only H&S ›
Multitask › *Close all floating windows* recovered it.

**Fix:** `OeaHnsFloatManager.closeAccessibilityHosted(context)` closes exactly
the sessions whose window type is `TYPE_ACCESSIBILITY_OVERLAY`, and the
service calls it from `onUnbind` and `onDestroy`. Floats hosted by "Display
over other apps" (`TYPE_APPLICATION_OVERLAY`) do not depend on the service and
are kept.

### 2. The divider could not be dragged from its own handle (Split)

The divider's only comfortable grab target is the "⇅ Swap" pill, and that
pill was a plain `setOnClickListener` TextView. A touch that starts on a
clickable child is consumed by the child, so the divider's own
`OnTouchListener` never saw the gesture: dragging *from the pill* did
nothing, and a slow drag that stayed inside the pill could fire **Swap** on
release instead of resizing. The remaining grab area was the ~4 dp strip
above and below the pill — effectively an undraggable divider, on a screen
whose whole pitch is "Drag the divider".

**Fix:** the handle now overrides `onInterceptTouchEvent` — a MOVE that
crosses the touch slop is intercepted (the pill receives `CANCEL`, never the
click) and routed to the same drag state the strip uses; a tap without
movement still swaps. One shared `seedDrag`/`moveDrag`/`endDrag` state covers
both entry points.

### 3. The divider position ignored window insets (Split)

The drag maths measured the finger against the split root's *outer* bounds
(`root.getLocationOnScreen()` + `root.height`), but the panes lay out inside
the root's padding — status bar, cutout and IME insets — and the fixed 26 dp
divider is not weight-bearing. The divider therefore trailed the finger by
roughly the top inset (tens of pixels on every phone) for the whole drag.

**Fix:** the ratio is computed by the pure
`OeaSplitLauncher.paneRatioForTouch(rawPosition, viewSize, contentStart,
contentEnd, dividerSize)`, which re-bases onto the content box and removes
the divider height before dividing — so the rendered divider top lands under
the finger. Pinned by `PocketSplitPolicyTest` (exact mid-screen case plus
clamp/degenerate-bounds cases).

### 4. A saved app pair with a missing member opened nothing (Split)

`OeaWorkspace.launchPair` returned silently when fewer than two members
resolved — a pair whose second app was uninstalled (or hidden;
`pruneHiddenApps` deliberately keeps a pair at one member) reacted to a tap
with *no reaction at all*, for ever. The Settings › Split screen pair list
had the same silence: the row simply vanished with no explanation.

**Fix:** the tap now toasts `OeaSplitLauncher.pairUnavailableMessage(...)`,
which names the missing package(s) — for a hidden or disabled member whose
key still resolves, it says "one of its two apps is no longer available
(uninstalled or hidden)". The Settings list shows the same status as the row
subtitle (only once the app list has loaded, so a pair is never mislabelled
while details are still fetching). Pinned by `PocketSplitPolicyTest`.

### 5. Console Split created Pocket rows with wrong labels and for apps that are not installed (Split)

`OeaSplitLauncher.launchPair(pkg1, pkg2)` passed `pkg.substringAfterLast('.')`
as the label. `PocketStore.ensure` only asks PackageManager for the real
label when the passed one is blank or equals the package name, so a row
created through this door kept "whatsapp", "w4b" or "orca" as its display
name — shown as the float title bar and split pane strip for the row's whole
life. The same path never checked that the package exists: a typo or a
since-uninstalled app was written into the Pocket store as a row whose pane
could only ever fail (and whose "Open installed app" fallback fails too).

**Fix:** `resolveTargetByPackage` no longer takes a label at all (blank →
PackageManager resolves label and launchable class), and `launchPair(pkg1,
pkg2)` verifies each package is installed *and* has a launchable activity
before any row is created, with a specific message per failure.

### 6. Rejections blamed "a real clone" for things that are not clones (Float + Split)

`resolveTarget` returns null both for real clones and for Activity-only OEA
screens (and the H&S split picker said "Choose an original app, not a
clone" for anything that failed). Telling the user to "choose the original
app" of an OEA screen that has no original is a wrong answer — the same
class of honesty bug `launchInOea` had already fixed for Float.

**Fix:** one source of truth, `OeaFloatingWindows.unavailableReason(...)`,
used by Float (`launchInOea`), `OeaSplitLauncher.launchPair(OeaAppInfo,
OeaAppInfo)` and both picks of the H&S "Split Two Apps" flow. Pinned by
`PocketSplitPolicyTest`.

### 7. Split reported success when Android refused to open it (Split)

`OeaHnsSplitActivity.open` swallowed any `startActivity` failure and
`launchTargets` still returned "Opened X and Y in OEA Pocket Split Screen."
**Fix:** `open` now returns whether the launch happened (and notes the fault),
and `launchTargets` reports "Android could not open OEA Pocket Split Screen."
on failure.

## Verification

- `python3 tools/check-kotlin.py` — **537 sources: STATIC CHECK OK**
  (brackets, kit calls, OEA symbols, manifests).
- `python3 tools/check-pocket-isolation.py` — **137 architecture guards OK**
  (the float teardown runs in the Home process only; no guest channel changed).
- JVM tests added to `PocketSplitPolicyTest` (4 new cases: divider ratio with
  insets + clamps/degenerate bounds, missing-pair message, rejection reasons).
  They run in Gradle CI — no JDK in this sandbox.
- Not verified here: any on-device behaviour (see checklist).

## Device checklist (Infinix XOS / API 33+, plus one API 26–32 device if available)

1. Float two phone apps, then Settings › Accessibility › turn **OEA Floating
   Window** off: both windows close, the keep-alive notification disappears
   and H&S › Multitask shows no active windows. Float again with the service
   back on — it opens (or reports the real gate). Repeat with only "Display
   over other apps" granted and the service off: those floats must **survive**
   the service toggle.
2. Open Split on two phone apps; drag the divider **from the "⇅ Swap" pill**
   — the divider follows the finger exactly (no lag of a status-bar height),
   both panes resize, and releasing without movement still swaps. Drag from
   the strip beside the pill too; a small tap on the pill swaps, nothing else
   does.
3. Rotate Split while dragging and after Swap; both panes resize cleanly.
4. Save an app pair on Home, uninstall (or hide) one member, tap the pair: a
   toast names the missing package instead of doing nothing. The same pair in
   Settings › Split screen shows the status line instead of vanishing.
5. Console: `split com.whatsapp com.telegram.messenger` on an installed pair
   opens Split with correct app names in the pane strips; `split
   com.not.here com.whatsapp` reports "not installed on this phone" and adds
   **no** Pocket row (check H&S › Pocket).
6. Reject a real clone and an Activity-only OEA screen from Float/Split and
   read the message: clone says clone, OEA screen says Activity-only.
