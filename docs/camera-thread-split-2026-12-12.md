# The camera's wrong-thread fault, and taking the camera apart to find it — 12 December 2026

From the stability log, on a real phone:

```
system on OeaCamera2 (worker)

CalledFromWrongThreadException: Only the original thread that created a view
hierarchy can touch its views.

  android.view.ViewRootImpl.checkThread(9947)
  android.view.ViewRootImpl.requestLayout(2070)
  android.view.View.requestLayout(26406)
  android.view.View.requestLayout(26406)
  android.view.View.requestLayout(26406)

contain: system was contained
```

Three things are wrong in that report, and only one of them is the crash.

1. **A view was touched from the camera thread.** `OeaCamera2` is a `HandlerThread`
   this app creates for Camera2. `requestLayout` on it means a view was asked to
   re-layout from there. Three nested `View.requestLayout` frames mean a view asked its
   *parent*: `setLayoutParams` on a child, called three levels down from the window.
2. **OEA recorded it as `system`.** The subsystem comes from the thread name; `OeaCamera2`
   matches none of the known prefixes, so it falls through to the catch-all. Nothing in
   the log even says "camera".
3. **Nobody could find the line.** The session, the screen, the develop pipeline and the
   settings sheet were one object in one 3,900-line file, so the camera thread could
   reach a view by construction and the stack named no OEA frame to blame.

This pass fixes the crash, gives the thread a name the fault log understands, and takes
the file apart so the second occurrence is either impossible or obvious.

---

## 1. What actually crossed the thread

`applyPreviewTransform()` was declared with the comment *"the preview transform…"* and
called from four places. Three were on the UI thread and one — the surface texture
callback — was not:

| call site | thread | what it did |
|---|---|---|
| `SurfaceTextureListener.onSurfaceTextureSizeChanged` | texture thread | `setTransform`, and `onCoverageChanged` → **a view's `text` and `visibility`** |
| `CameraCaptureSession.onConfigured` | `OeaCamera2` | `setTransform`, and the coverage callback |
| `TextureView.addOnLayoutChangeListener` | UI (already correct) | `setTransform` |
| `refreshTransform()` | UI (already correct) | `setTransform` |

`onCoverageChanged` was wrapped in `host.runOnUiThread { … }` at the *receiver*. That is
the classic shape of this bug: the hop is real, but it lives three layers away from the
call, so the next call site added forgets it. Two call sites here never had it —
`onCoverageChanged(OeaCameraOptics.coverageNote(...))` after a transform, and
`applyPreviewTransform()` inside `onConfigured`, which also set a `LayoutParams`.

So the fix is not "add `runOnUiThread` in one more place". It is:

* every view touch in the camera moved to **one** function, `deliver { }`, which posts
  to the main looper and calls through when it is already there;
* every callback the session can raise goes through it — `onStatus`, `onReady`,
  `onCoverageChanged`, `onPreviewBuffer`, `onRecordingAbandoned` — through a single
  `OeaCameraCallbacks` interface;
* the session no longer holds a single view. It holds the `TextureView` only because it
  must call `setTransform` on the thing it previews into, and it imports no widget at all.

`OeaCameraStructureTest` asserts all of that as text, so it cannot be undone quietly.

## 2. Why the log said `system`

`OeaFaultShield.subsystemOf` maps known thread-name prefixes (`oea-…`, `GLThread`) and
known stack classes; `OeaCamera2` is neither, so a camera fault lands in `system`, where
"contained" is the only reasonable action and nothing points at the camera. The camera's
thread now names itself under the prefix the shield already understands, and the camera's
own screens are attributed from their class names, so a repeat would be recorded as
`miniapps:camera` — named, countable, and listed in **Settings › Stability** under the
app that caused it.

## 3. Taking it apart

The instruction that produced this pass: *scatter it to its base points and put it back
together*, rather than guessing at the one line. The camera is now five files with one
job each, joined by an interface:

| file | lines | job | thread |
|---|---:|---|---|
| `miniapps/OeaCameraApp.kt` | 453 | preferences, external-capture results, entry point | UI |
| `miniapps/OeaCameraScreen.kt` | 2012 | viewfinder, controls, gestures, capture orchestration | UI only |
| `camera/OeaCameraWorker.kt` | 1206 | every Camera2 object and callback | its own `HandlerThread` |
| `camera/OeaCameraPipeline.kt` | 422 | the still after the shutter: turn, crop, filter, EXIF, file | develop executor |
| `camera/OeaCameraPublisher.kt` | 125 | telling MediaStore the file exists | caller's |
| `camera/OeaCameraSession.kt` | 118 | the contract between the two | — |

Before: **3,903 lines** in one file, one object holding all of it, and a 1,150-line class
nested inside it. The rules the split enforces:

* the screen cannot name a Camera2 class — it sees `OeaCameraSession`;
* the worker imports no widget — it has no views to touch even by accident;
* the pipeline touches neither a view nor a camera — it is a bitmap in, a file out;
* publishing is one object, because a clip that never reached the gallery and a
  published copy that kept pre-touch-up pixels were both invisible from the file that
  called them.

Nothing about the camera's behaviour was changed by the move. The geometry, the aspect
crop, the orientation rule and the capture request are the same code, in the place they
belong.

---

## Verification

* `python3 tools/check-kotlin.py` — 500 sources: brackets, toolkit calls, declared OEA
  symbols, manifests.
* `python3 tools/check-vitals.py` — 10 guards, 389 sources.
* `python3 tools/check-workflows.py` — 3 files parse.
* Every grep-only block in `OEA Launcher APK` passes locally, including the whole camera
  block, which was **retargeted** to the file each line now lives in — and extended with
  the four guards that keep the split honest (no widget import in the worker, one
  `deliver { }`, no Camera2 class in the screen, and the app file under 600 lines).
* New JVM test: `OeaCameraStructureTest` — seven assertions covering the layering, the
  single thread boundary, and the publisher.
* Not verified here: the Gradle build and the APK checks need the CI runner; a phone is
  the only thing that can confirm the preview and the capture still agree.

Device checklist: open the camera, rotate the phone through all four orientations with
the preview running, change the aspect chip, record and stop a clip, take a burst, and
check **Settings › Stability** shows nothing new.
