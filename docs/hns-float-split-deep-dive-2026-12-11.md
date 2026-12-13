# H&S Float / Split — Deep Dive: Why Pressing Float or Split Produces Nothing (2026-12-11)

> **Historical investigation — superseded for normal Float/Split (2026-12-12).**
> This document describes the former VirtualDisplay / live-window pipeline and
> classes that have since been removed (`OeaLiveWindowManager`,
> `OeaLiveWindowSession`, `OeaMultitaskLauncher`, `OeaCloneSplitActivity`).
> Normal phone Float and Split now use mandatory Pocket routing (a disposable
> per-Pocket UI process + SurfacePackage on API 30+, compatibility renderer on
> API 26–29); only the explicit Stage-B diagnostics experiment retains projection code.
> Keep the device findings below as historical evidence, not current control flow.

Investigation only. Per the working agreement for this session, no fixes were
applied to the float/split projection pipeline itself; this document records
where the pipeline can die, how each failure surfaces (or fails to), and what
to test on a device to tell the hypotheses apart.

**Status of evidence in this document:**

- ✅ verified by reading the code in this repository, static analysis only
- ❌ NOT verified: any on-device behaviour. No device was available in this
  session. Every device-behaviour claim is a hypothesis until the Stage-B
  report (`OEA Settings › Multitasking`) is captured on the phone.

Related fixes made in the same session (separate from this deep dive):

- **Issue #2 (re-clone loop):** `OeaHnsCloneInstall.isOurClone` now accepts a
  clone built by an older OEA identity via system-held installer provenance
  (`installedByOea`), so an OEA data clear / reinstall no longer orphans every
  installed clone.
- **Issue #3 (uninstall dead-end):** `OeaHnsCloneInstallActivity` now handles
  `STATUS_PENDING_USER_ACTION` on the stale-removal path (launches the system
  confirmation instead of reporting "status -1" as a refusal), and the
  "Uninstall the old copy" button now routes its result back through
  `staleRemovalIntent` instead of a receiver nothing handles.

---

## 1. The dominant cause (already fixed elsewhere)

For most of this feature's life the float/split pipeline was never reached at
all. The chain was:

1. OEA's clone signing identity lives in app-private storage
   (`OeaHnsSigningIdentity`, `OeaApkV2Signer.kt`). Clearing OEA's data or
   reinstalling OEA regenerates it.
2. `isOurClone` compared installed clones against the *current* identity →
   mismatch → `reconcile` cleared `installedPackage` → the record said "not
   installed" for an app that *was* on the phone.
3. Float/Split on a record that is not installed routes into the install flow
   (`OeaFloatingWindows.launchClone`, `OeaSplitLauncher.launchPair`), never
   into projection.
4. The install flow then collided with the old copy (same deterministic
   package name, different key) and the escape hatch — uninstall — was dead
   (issue #3), so the user was stuck in a loop with no window and no pane.

With #2 and #3 fixed, Float/Split can now reach the projection pipeline for
the first time. The rest of this document is about what happens *then*.

## 2. The pipeline, gate by gate (float on an installed clone)

Entry: `OeaHnsFloatManager.openFloating` (`OeaHnsFloatManager.kt:117`) →
`OeaLiveWindowManager.start` (`OeaLiveWindowManager.kt:89`) →
`OeaLiveWindowSession.startInternal` (`OeaLiveWindowSession.kt:113`) →
`OeaProjectionLaunch.launch` (`OeaProjectionLaunch.kt:169`).

| # | Gate | Where | How failure surfaces |
|---|------|-------|----------------------|
| 0 | Clone not installed | `openFloating` branch on `record.installed` | Install activity opens (visible; was a dead end before the #2/#3 fixes) |
| 1 | Accessibility service not bound | `OeaHnsFloatManager.kt:121` | Toast "Turn on OEA Floating Window…" — visible (renamed from "OEA Assistant…" on 2026-12-11: the gate is `OeaFloatingWindowService`, whose switch is labelled "OEA Floating Window" — a different service from "OEA Assistant") |
| 2 | No launchable activity | `OeaMultitaskIntents.resolve` in `OeaLiveWindowManager.start` | Toast — visible |
| 3 | Target activity lacks `allowEmbedded` | `OeaProjectionPolicy.check`, `OeaLiveWindowManager.kt:122` | Toast with `blockedMessage` — visible. Clones are patched with `allowEmbedded` by `OeaAxmlPatcher.kt:396-422`, so this should not fire for a patched clone |
| 4 | 3 windows open / a launch in flight | `canStart`, `isLaunching` | Toast — visible |
| 5 | **Virtual display creation refused** | `OeaLiveWindowSession.kt:118-124` | **Nothing is drawn — see §3.1** |
| 6 | **Overlay window attach fails** | `OeaLiveWindowSession.kt:143-157` | **Nothing is drawn — see §3.2** |
| 7 | Launch ladder refuses (trampoline, BAL, OEM) | `OeaProjectionLaunch.launch` | Window already exists → FAILED badge + route-by-route evidence in the status line — visible |
| 8 | Target never lands on the display / leaks to phone | Step 4 of the ladder | FAILED badge + reason — visible |
| 9 | No new frame within 6 s of landing | `OeaLiveWindowSession.kt:216` | FAILED badge — visible |

Split (`OeaCloneSplitActivity` → `OeaLiveWindowManager.startInPane`) shares
gates 1–9 with two differences noted in §4.

## 3. Confirmed silence paths (code-verified)

### 3.1 Virtual display failure happens before any window exists

`startInternal` creates the display **first** (step 1, line 118) and attaches
the overlay **second** (step 2, line 143). When `OeaVirtualDisplayHost.create`
returns `Failed`, `fail()` runs while `overlay` is still null:

```kotlin
// OeaLiveWindowSession.kt:543
private fun fail(message: String, ...) {
    state = OeaProjectionState.FAILED
    runOnMain {
        overlay?.setStatusBadge("FAILED", ...)   // overlay == null → no-op
        overlay?.setStatusLine(message)
    }
}
```

The user has, by this point, already been told by toast
"Starting a live window for X." (`OeaLiveWindowManager.start` returns before
the session does any work). Result: an optimistic "Starting…" message and then
**nothing at all** — no window, no error, no evidence. The evidence list built
by `fail` goes nowhere anyone can see.

`OeaVirtualDisplayHost.create` (`OeaVirtualDisplayHost.kt:168`) tries a
five-rung flag ladder and fails only when *every* rung is refused — some
manufacturers cap or block virtual displays for ordinary apps. That is exactly
the class of device this feature has never worked on.

### 3.2 Overlay attach failure leaves no window and swallows the error

`OeaLiveWindowOverlay.attach` (`OeaLiveWindowOverlay.kt:127-161`) rethrows
after cleanup if `windowManager.addView` fails, and line 153 has an early
`wm ?: return` that returns **without throwing and without adding the
window**. In `startInternal`:

```kotlin
// OeaLiveWindowSession.kt:143-157
try {
    o.attach(startX, startY)     // or attachAsPane for splits
    overlay = o                  // ← only set AFTER attach succeeds
    ...
} catch (t: Throwable) {
    fail("The floating window could not be opened: ...")  // overlay still null → no-op
}
```

So any attach failure — `BadTokenException`, null `wm`, pane parent problems —
produces the same result as §3.1: `fail()` writes to a null overlay and the
user sees nothing. The `wm ?: return` variant is worse: it is silent even to
the code, because no exception is raised and the session believes it has a
window it never got.

### 3.3 Failed sessions without a window can never be closed

`OeaLiveWindowManager.prune` (`OeaLiveWindowManager.kt:212-215`) removes only
`STOPPED` sessions; `FAILED` sessions stay and keep occupying a slot
(`canStart` = `count() < MAX_WINDOWS`, `MAX_WINDOWS = 3`). A session that
failed before its window attached has no close button, so the user cannot
remove it. After three such attempts:

> "Up to 3 live windows can run at once. Close one first."

— with nothing on screen to close. Only restarting the accessibility service
(`detach`) clears the list. For split, `OeaCloneSplitActivity.onDestroy` stops
its sessions, so the squat is bounded there; for float it is not.

### 3.4 The success report is optimistic

`openFloating` reports success as
`OeaLiveWindowManager.find(pkg, null) != null` (`OeaHnsFloatManager.kt:128`).
`find` prunes only `STOPPED`, so a session that has already failed still
counts: the toast says the window is starting (or "already has a live
window") at the moment it is in fact dead or dying.

## 4. Split-specific differences

1. **Same silence, different shape.** Gates 5 and 6 happen before
   `attachAsPane` runs, so a display or attach failure leaves the pane at its
   background colour (`0xFF050A14`) with no note. The pane-level note
   (`kit.note(topPane, …)`) is only written when `startInPane` returns null —
   which happens for service-off, slot-full and no-launchable-activity, not
   for these.
2. **No up-front policy check.** `startInPane`
   (`OeaLiveWindowManager.kt:149`) does not run `OeaProjectionPolicy.check`,
   unlike `start`. The ladder itself re-checks at step 0
   (`OeaProjectionLaunch.kt:~230`) and fails with the full blocked message,
   but only *after* the display is created and the pane attached — and the
   message lands in the pane's small status line, not in a pane note.
3. **Sequential launches.** The second pane waits for the first launch to
   settle (`whenIdle`), so a hanging first ladder (up to ~60 s of route
   attempts) delays the second half visibly doing nothing.

## 5. Ranked hypotheses for "never worked on device"

To be settled by the Stage-B report on the actual phone, in this order:

1. **The install loop (highest confidence, now fixed).** Almost every attempt
   died in gates 0/3 of §2's flow *before* projection — the reported symptom
   is fully explained by #2 + #3. Verify first: after the fixes, one Float
   should either open the window or produce a *new, specific* error.
2. **OEM refuses the projection architecture.** The ladder's own headlines
   (`OeaProjectionLaunch.kt:~370-410`) were written against an Infinix/XOS
   device that throws `SecurityException … launchDisplayId` on direct routes
   and refuses every task-move API on the re-parent route. On such a device
   the window *does* appear — with FAILED badge and evidence — so this is
   "does not work" but not "nothing appears".
3. **Virtual display refused → true silence (§3.1).** Matches "nothing
   appears" exactly. Distinguished from (1) by: accessibility service ON,
   clone installed, toast "Starting a live window…" shown, then nothing.
4. **Accessibility service never enabled.** Produces a toast, not silence —
   but the Multitask tab's readiness banner is computed from
   `canDrawFloating` (overlay permission OR service), and claims the feature
   works "without Accessibility" (`OeaHnsApp.kt:~472`), which is false for
   installed clones and real-app splits. A user could reasonably believe they
   were fully set up.

**What to capture on device:** Float an installed clone with the
accessibility service on, then read `OEA Settings › Multitasking` (Stage-B
report / evidence log). Every gate in §2 that fires writes an evidence line
except the two silence paths — their absence *is* the signal.

## 6. Follow-ups deliberately NOT done in this session

Listed so they are not lost; all are code-verified gaps from §3–§4:

1. Attach the overlay (or at least a stub error surface) before creating the
   display, or make `fail()` reachable without an overlay — removes both
   silence paths (§3.1, §3.2).
2. Fix `OeaLiveWindowOverlay.attach`'s `wm ?: return` to throw, so a missing
   WindowManager is reported like any other attach failure (§3.2).
3. Prune `FAILED` sessions from slot counting, or give windowless failures a
   close path — removes the un-closeable "close one first" state (§3.3).
4. Compute the float outcome from session *state* rather than presence, so
   the toast cannot claim success for a failed session (§3.4).
5. Run the policy check in `startInPane` and surface it as a pane note, like
   `start` does (§4.2).
6. Correct the Multitask readiness banner: real-app float/split requires the
   accessibility service; overlay permission alone only covers OEA's own
   mini-apps (§5.4).
7. `OeaHnsStore.delete` still calls `uninstall` with the dummy receiver, so
   deleting a clone from H&S leaves the package behind (same class of bug as
   issue #3, different call site). Self-heals on the next install attempt via
   the now-working stale-removal path, but the deletion itself lies.
