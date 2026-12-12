# Camera framing and Console's file list — 12 December 2026

Two reports from the phone, taken at face value:

1. **The camera does not save what it showed.** "The angle of what I'm snapping is not
   the angle of what I'm seeing… I want to snap what is straight."
2. **Console claims things it does not do.** "In that file-format place Console is
   there and VIP and Image are not… full of console, work on console not being able to
   see downloads — it claims download, but there's nothing there."

Both were code facts, and both are repaired here. Every claim below is traceable to a
line in this tree.

---

## 1. The camera: the crop was asked in the sensor's coordinates

### What was wrong

`saveFrame` read the delivered JPEG's EXIF tag, took the rotation from it, and then
asked the aspect crop for the *user's* shape (`3f/4f` on a portrait phone). But at the
moment of the crop the pixels had not been turned yet: they were either a landscape
buffer with a tag on it, or — when the still was developed — a decoded landscape buffer
that was turned *after* nothing was cropped but *before* `saveProcessed` cropped it.

Two separate faults came out of the same tangle:

* **The crop and the frame disagreed.** `saveProcessed` crops in the shape it is given.
  Given the upright shape while holding sensor-layout pixels, a 4:3 request keeps a
  wide slice of a scene the viewfinder showed as a tall one. That is a photograph of a
  *different part of the scene* from the one that was framed — exactly the report.
* **A HAL that wrote no tag was read as "upright".** `getAttributeInt(TAG_ORIENTATION,
  ORIENTATION_NORMAL)` answers `1` both for "this file is upright" and for "this file
  says nothing about it". Silence was therefore taken as uprightness, a sideways still
  was written with `ORIENTATION_NORMAL`, and every gallery trusted the tag and showed
  it on its side while the viewfinder had shown it straight.

### What changed

* `OeaCameraOptics.stillGeometry(bufferAspect, orientationTag, mirrored)` is the one
  place that decides **which way up the delivered pixels are** and **whether a pixel
  turn is needed before anything touches them**. It is measured, not assumed: the
  buffer's own width-over-height comes from the JPEG header. A landscape buffer of a
  portrait picture needs the tag's quarter turn before any pass runs; a portrait-stored
  buffer is already upright and is not turned at all. A half turn (tag 3) is never
  treated as a quarter turn, and an unmeasured buffer (the snapshot fallback) invents
  nothing.
* `saveFrame` measures the delivered buffer once and takes its turn from
  `stillGeometry` instead of from the tag alone. `turnPixels` therefore runs on the
  *right* quarter, and `saveProcessed` crops in the shape the user chose — which is
  finally the right question, because the pixels are upright by then.
* The delivered tag is read with `getAttribute` (which answers `null` for an absent
  tag) rather than `getAttributeInt(…, NORMAL)` (which cannot tell absent from 1). When
  the camera wrote nothing, OEA writes the orientation it asked the camera for, so the
  file describes its own pixels instead of claiming to be upright.
* `jpegOrientation()` now describes the **still** buffer (`stillSize`), not the preview
  buffer. They are different sizes, and a still tagged for a different buffer's shape
  reads sideways in every other gallery.

### The crop guide was drawing the wrong rectangle

`GridOverlayView` — the view behind the "Saved area" line in the screenshot — was a
full-window child. The window is the preview panel **plus its letterbox**, so the guide
compared the still's shape against a shape the lens never produced and shaded bands the
camera was never going to crop. It is now sized to the preview panel inside
`layoutViewfinder`, which is the upright sensor frame it is a statement about, and the
guide's shape is the chip's shape as the user sees it (`stillAspect(ratio, true)`)
instead of being flipped by the window's orientation. Full now keeps the whole panel,
which is the truth and shades nothing.

### The screen now says what the shutter will save

A short bar under the pro controls is drawn in the shape of the file the shutter will
produce, and follows the aspect chip. It is strictly a preview — nothing about it
reaches the captured file — but "the angle I am snapping" should be answerable before
the tap, not afterwards in the gallery.

### What this cannot tell you

Preview orientation on a particular vendor HAL, flash behaviour on auto, and the
rotation tag a given phone writes are things only hardware answers. The maths is pinned
by JVM tests (`OeaCameraOpticsTest`, 33 cases) and the wiring by guards in
`OEA Launcher APK`; the device checklist is: rear and front camera, phone upright and
turned, 4:3 / 16:9 / 1:1 / Full, with a filter on, a portrait pass on, and a mirrored
selfie — then open each file in another gallery and confirm the framing and the
orientation match the viewfinder.

---

## 2. Console: the Downloads tile, and a file manager that ignored its own intents

### The Downloads tile counted a place as if it were a kind of file

Every row in the index carries exactly one category, decided by what the file *is*: a
JPEG is an image wherever it sits. That is right for images, video, audio, documents,
zips and installers — and wrong for Downloads, which is not a kind of file but where
files arrive. `OeaFileCategory.of` only returns `DOWNLOAD` for a file whose type is
**not recognised** and whose folder is called `Download`. On a real phone the Download
folder is full of screenshots, videos and zips, all recognised, so every one of them
was counted under its type and the Downloads tile read **"Empty"** above a full folder.

Now `OeaFileIndex.Snapshot.inCategory(DOWNLOAD)` answers about the *place*: every row
whose path or folder says it is inside a Download folder, unioned with the rows the
classifier already placed there. The other tiles keep their single-category answer, so
nothing is double-counted in a way that loses a file: a download appears under its type
*and* under Downloads, which is what a folder of downloads means, and the page says so
in one line rather than leaving the overlap to look like a counting bug.

Rows also now carry `path` (`primary:Download/Books`), because `folder` is a display
name and a file in `Download/Books` has the folder name "Books". `path` is optional, so
an index written by an older build still loads, and the folder name alone is still
enough on its own.

### Console advertised intents and never read them

Console declares `VIEW`, `OPEN_DOCUMENT_TREE`, `GET_CONTENT` and `SEND` for folders,
archives, PDFs, text and installers — which is what puts it in another app's "Open
from" list. It then ignored the intent: the app appeared in that list, the user picked
it, and the Console they got was the **System** tab with no sign the file existed. That
is worse than not declaring the intent at all, and it is precisely "console shows but I
don't know if it opens anything".

Now:

* `OeaConsoleApp.incomingDocument` reads `data` **and** `EXTRA_STREAM` for the actions
  Console actually claims, and the tab opens on Files when there is one.
* `ConsoleFiles.openIncoming` identifies the file (name, provider type, first bytes —
  the same `OeaFileKinds` decision a tap in the list uses) and takes the route: a
  picture to EMAGE, video or audio to VIP, a PDF/archive/installer to Console's own
  reader, anything else to Android's chooser with the reason shown.
* A **folder** sent this way is adopted as a root when Android lets OEA keep the grant,
  and when it will not, the message says so instead of showing the categories page and
  looking like nothing happened (`OeaStorage.adoptUri` reports failure rather than
  swallowing it).
* The app bar says "Opening a file sent by another app", so the tap visibly registered.

**Not done, deliberately:** pictures and video were *not* added to Console's intent
filters. EMAGE and VIP own those media, and three OEA apps offering themselves for one
photo is the "Open from" list the user was complaining about. The list is shorter
because the entries that remain now work.

---

## Verification

* `python3 tools/check-kotlin.py` — 478 sources, brackets balanced, kit calls resolve,
  OEA symbols declared, manifests consistent.
* `python3 tools/check-vitals.py` — 10 guards, 376 sources.
* `python3 tools/check-workflows.py` — 3 files parse.
* Every grep block in `OEA Launcher APK` that touches these files passes locally,
  including the camera/torch block and the console block, plus the new guards added for
  the orientation rule, the panel-sized guide, the intent entry point and the Downloads
  place rule.
* JVM tests added to `OeaCameraOpticsTest` for `stillGeometry`, and to
  `OeaFileIndexTest` for the Downloads place rule, nested download paths, and an index
  written before `path` existed. The Gradle test run itself needs the CI runner.

Device checklist for Console: grant the Download folder, confirm the Downloads tile
counts what is in it; then from Files by Google / another file manager pick Console
from "Open from" for a PDF, a zip, a folder and a text file, and confirm each opens the
screen that was promised.
